package dev.apksim.web;

import android.webkit.CookieManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * CookieManager.getInstance() is one {@link SimCookieManager}. Robolectric resets only its own providers' shadows, so
 * SimRunner's resetState calls {@link #reset()} between tests (when this class was loaded): a test starts with an empty
 * jar, as it did with Robolectric's own shadow.
 */
@Implements(CookieManager.class)
public class ShadowSimCookieManager {
  private static SimCookieManager instance;

  @Implementation
  protected static synchronized CookieManager getInstance() {
    if (instance == null) instance = new SimCookieManager();
    return instance;
  }

  public static synchronized void reset() {
    instance = null;
  }
}
