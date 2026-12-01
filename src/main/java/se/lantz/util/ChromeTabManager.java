package se.lantz.util;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.text.MessageFormat;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import se.lantz.model.MainViewModel;

public class ChromeTabManager
{
  private static final Logger logger = LoggerFactory.getLogger(ChromeTabManager.class);
  // volatile ensures thread safety between the WebSocket listener thread and your main thread
  private volatile WebSocket activeTabSocket;
  private final AtomicInteger commandId = new AtomicInteger(1);
  private final HttpClient client = HttpClient.newHttpClient();
  private final int port = 9222;
  private final MainViewModel model;
  private String currentUrl = "";
  private String currentSearchUrl = "";
  private Map<String, String> resourcesSearchUrlMap;
  //Timer to not trigger a load in the browser when switching game quickly
  private Timer debounceTimer;
  private final int DEBOUNCE_TIME_MS = 1000;

  public ChromeTabManager(MainViewModel model, Map<String, String> resourcesSearchUrlMap)
  {
    this.model = model;
    this.resourcesSearchUrlMap = resourcesSearchUrlMap;
    model.addPropertyChangeListener("gameSelected", e -> gameChanged());
    model.getInfoModel().addPropertyChangeListener("title", e -> gameChanged());

    //Shutdown hook to close the browser at exit.
    Runtime.getRuntime().addShutdownHook(new Thread(() -> closeBrowser()));
  }

  private void gameChanged()
  {
    if (activeTabSocket != null)
    {
      if (debounceTimer != null && debounceTimer.isRunning())
      {
        debounceTimer.stop();
      }
      debounceTimer = new Timer(DEBOUNCE_TIME_MS, (e) -> {
        String newTitle = model.getInfoModel().getTitle();
        boolean isC64 = model.getSystemModel().isC64();
        try
        {
          logger.debug("New title: " + newTitle);
          openUrl(currentUrl, newTitle, isC64);
        }
        catch (Exception ex)
        {
          //Just log
          logger.warn("Could not navigate in browser", ex);
        }
      });
      debounceTimer.setRepeats(false);
      debounceTimer.start();
    }
  }

  public String getSearchUrl(String url, String gameTitle, boolean isC64)
  {
    //Do not include gamelist views in searches   
    if (gameTitle.length() > 0 && !model.getCurrentGameDetails().getViewTag().startsWith("GIS:"))
    {
      String searchUrl = resourcesSearchUrlMap.get(url);
      if (searchUrl != null)
      {
        //Strip the string from non-alphanumeric chars and use %20 for space
        String cleanedTitle = gameTitle.replaceAll("[^a-zA-Z0-9 ]", "") // 1. Remove non-alphanumeric (keeps single spaces)
          .replaceAll(" {2,}", " ")        // 2. Collapse 2 or more spaces into exactly ONE space
          .replaceAll(" ", "%20");         // 3. Turn all single spaces into %20

        String systemType = isC64 ? "1" : "3";
        searchUrl = MessageFormat.format(searchUrl, cleanedTitle, systemType);
        return searchUrl;
      }
    }
    //Return empty, no search for the site
    return "";
  }

  public synchronized void closeBrowser()
  {
    try
    {
      // 1. Fetch the browser-level WebSocket URL from /json/version
      HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/json/version")).build();
      String json = client.send(req, HttpResponse.BodyHandlers.ofString()).body();

      Matcher m = Pattern.compile("\"webSocketDebuggerUrl\":\\s*\"([^\"]+)\"").matcher(json);
      if (m.find())
      {
        // 2. Connect briefly to the browser socket and send Browser.close
        WebSocket browserWs = client.newWebSocketBuilder().buildAsync(URI.create(m.group(1)), new WebSocket.Listener()
          {
          }).join();

        String closeCmd = String.format("{\"id\": %d, \"method\": \"Browser.close\"}", commandId.getAndIncrement());
        browserWs.sendText(closeCmd, true).join();
        browserWs.sendClose(WebSocket.NORMAL_CLOSURE, "Shutting down").join();
      }
    }
    catch (Exception ignored)
    {
      // Chrome is already closed or unreachable—nothing left to do
    }
    finally
    {
      activeTabSocket = null;
    }
  }

  public synchronized void openUrl(String url, String title, boolean isC64) throws Exception
  {
    String searchUrl = getSearchUrl(url, title, isC64);
    if (url.equals(currentUrl) && searchUrl.isEmpty())
    {
      //Same URL as before, ignore.
      return;
    }
    if (!searchUrl.isEmpty() && searchUrl.equals(currentSearchUrl))
    {
      //Same search again, ignore.
      return;
    }

    // 1. If there is no active connection (never opened, or user closed it), launch & connect
    if (activeTabSocket == null)
    {
      launchChrome();
      String wsUrl = waitForTabWebSocketUrl();
      activeTabSocket = connectToTab(wsUrl);
    }
    // 2. Navigate using the existing tab
    String payload = String.format("{\"id\": %d, \"method\": \"Page.navigate\", \"params\": {\"url\": \"%s\"}}",
                                   commandId.getAndIncrement(),
                                   searchUrl.isEmpty() ? url : searchUrl);
    activeTabSocket.sendText(payload, true).join();
    this.currentUrl = url;
    this.currentSearchUrl = searchUrl;
    //3. Reload, needed for breadbin to get the page updated.
    if (url.contains("breadbin"))
    {
      reload(searchUrl.isEmpty() ? url : searchUrl);
    }
  }

  public synchronized void reload(String url)
  {
    String js = String.format("window.location.href = '%s'; window.location.reload(true);", url);
    String payload =
      String.format("{\"id\": %d, \"method\": \"Runtime.evaluate\", \"params\": {\"expression\": \"%s\"}}",
                    commandId.getAndIncrement(),
                    js);
    activeTabSocket.sendText(payload, true).join();
  }

  private WebSocket connectToTab(String wsUrl)
  {
    WebSocket.Listener listener = new WebSocket.Listener()
      {
        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason)
        {
          clearAtTabClose();
          return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error)
        {
          clearAtTabClose(); // Automatically resets if Chrome crashes or force-closes
        }
      };

    return client.newWebSocketBuilder().buildAsync(URI.create(wsUrl), listener).join();
  }
  
  private void clearAtTabClose()
  {
    currentUrl = "";
    currentSearchUrl = "";
    activeTabSocket = null; // Automatically resets when closed
  }

  private void launchChrome() throws Exception
  {
    String tempProfileDir = System.getProperty("java.io.tmpdir") + "chrome-cdp-profile";
    new ProcessBuilder(findChromePath(),
                       "--remote-debugging-port=" + port,
                       "--user-data-dir=" + tempProfileDir,
                       "--no-first-run",
                       "--no-default-browser-check").start();
  }

  private String waitForTabWebSocketUrl() throws Exception
  {
    HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/json")).build();
    Pattern tabPattern = Pattern.compile("\"type\":\\s*\"page\"[\\s\\S]*?\"webSocketDebuggerUrl\":\\s*\"([^\"]+)\"");

    for (int i = 0; i < 20; i++)
    {
      try
      {
        String json = client.send(req, HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = tabPattern.matcher(json);
        if (m.find())
          return m.group(1);
      }
      catch (Exception ignored)
      {
      }
      Thread.sleep(500);
    }
    throw new RuntimeException("Timed out waiting for Chrome debugging port.");
  }

  private String findChromePath()
  {
    String[] paths = { "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                       "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
                       System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe" };
    for (String path : paths)
    {
      if (new File(path).exists())
        return path;
    }
    throw new RuntimeException("Could not find chrome.exe.");
  }
}
