package dev.apksim.web;

import android.graphics.Bitmap;
import android.webkit.WebBackForwardList;
import android.webkit.WebHistoryItem;
import java.util.List;

/** A snapshot of a page's back-forward list, as WebView.copyBackForwardList answers it. */
final class WebHistory extends WebBackForwardList {
  /** One entry: what the callbacks learned of the page. */
  static final class Entry {
    String url;
    String originalUrl;
    String title;

    Entry(String url, String originalUrl) {
      this.url = url;
      this.originalUrl = originalUrl == null ? url : originalUrl;
    }
  }

  private final Item[] items;
  private final int index;

  WebHistory(List<Entry> entries, int index) {
    items = new Item[entries.size()];
    for (int i = 0; i < items.length; i++) {
      Entry e = entries.get(i);
      items[i] = new Item(i, e.url, e.originalUrl, e.title);
    }
    this.index = index;
  }

  @Override
  public WebHistoryItem getCurrentItem() {
    return index >= 0 && index < items.length ? items[index] : null;
  }

  @Override
  public int getCurrentIndex() {
    return index;
  }

  @Override
  public WebHistoryItem getItemAtIndex(int i) {
    return i >= 0 && i < items.length ? items[i] : null;
  }

  @Override
  public int getSize() {
    return items.length;
  }

  @Override
  protected WebBackForwardList clone() {
    return this;
  }

  public Object $$robo$getData() {
    return Robo.data(WebBackForwardList.class, this);
  }

  private static final class Item extends WebHistoryItem {
    private final int id;
    private final String url;
    private final String originalUrl;
    private final String title;

    Item(int id, String url, String originalUrl, String title) {
      this.id = id;
      this.url = url;
      this.originalUrl = originalUrl;
      this.title = title;
    }

    @Override public int getId() { return id; }
    @Override public String getUrl() { return url; }
    @Override public String getOriginalUrl() { return originalUrl; }
    @Override public String getTitle() { return title; }
    @Override public Bitmap getFavicon() { return null; }
    @Override protected WebHistoryItem clone() { return this; }
    public Object $$robo$getData() { return Robo.data(WebHistoryItem.class, this); }
  }
}
