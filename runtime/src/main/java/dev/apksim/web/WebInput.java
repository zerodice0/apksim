package dev.apksim.web;

import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * What a WebView does with the input it is given, as WebKit takes it (docs/internals/webview.md "Input"): a touch that
 * stays within the slop is a click at its end, one that moves past it scrolls (the finger's own deltas as scroll-wheel
 * events, then a fling at the tracker's speed), the wheel scrolls at the pointer, keys and text go in as the Mac's key
 * events and {@code insertText:}. Coordinates go to native code in CSS pixels.
 */
final class WebInput {
  private static final long DOUBLE_TAP_MS = 300;
  private static final float DOUBLE_TAP_CSS_PX = 20;
  // android.view.KeyEvent values, which are not compile-time constants in the framework jar this is built against.
  private static final int K_DEL = 67;
  private static final int K_FORWARD_DEL = 112;
  private static final int K_ENTER = 66;
  private static final int K_NUMPAD_ENTER = 160;
  private static final int K_TAB = 61;
  private static final int K_ESCAPE = 111;
  private static final int K_DPAD_LEFT = 21;
  private static final int K_DPAD_RIGHT = 22;
  private static final int K_DPAD_DOWN = 20;
  private static final int K_DPAD_UP = 19;
  private static final int K_MOVE_HOME = 122;
  private static final int K_MOVE_END = 123;
  private static final int K_PAGE_UP = 92;
  private static final int K_PAGE_DOWN = 93;
  private static final int A_DOWN = 0, A_UP = 1, A_MOVE = 2, A_CANCEL = 3;  // MotionEvent.ACTION_*
  private static final int SHIFT = 1 << 17, CONTROL = 1 << 18, OPTION = 1 << 19, COMMAND = 1 << 20;

  private final WebPage page;
  private final View view;

  private VelocityTracker tracker;
  private float downX, downY, lastX, lastY;
  private boolean scrolling;
  private long lastTapTime = Long.MIN_VALUE;
  private float lastTapX, lastTapY;

  WebInput(WebPage page, View view) {
    this.page = page;
    this.view = view;
  }

  private float density() {
    return view.getResources().getDisplayMetrics().density;
  }

  // ---------------------------------------------------------------- touch and wheel

  boolean touch(MotionEvent e) {
    float d = density();
    ViewConfiguration vc = ViewConfiguration.get(view.getContext());
    switch (e.getActionMasked()) {
      case A_DOWN -> {
        view.requestFocus();
        downX = lastX = e.getX();
        downY = lastY = e.getY();
        scrolling = false;
        if (tracker != null) tracker.recycle();
        tracker = VelocityTracker.obtain();
        tracker.addMovement(e);
        // A page that scrolls keeps its parents from taking the gesture, as a device's WebView does.
        if (view.getParent() != null && (view.canScrollVertically(1) || view.canScrollVertically(-1))) {
          view.getParent().requestDisallowInterceptTouchEvent(true);
        }
      }
      case A_MOVE -> {
        if (tracker == null) return true;
        tracker.addMovement(e);
        float x = e.getX(), y = e.getY();
        if (!scrolling && Math.hypot(x - downX, y - downY) > vc.getScaledTouchSlop()) {
          scrolling = true;
          // What the finger moved before it was known to be a scroll goes with the first event.
          page.scroll(downX / d, downY / d, (x - downX) / d, (y - downY) / d, 1);
        } else if (scrolling) {
          page.scroll(x / d, y / d, (x - lastX) / d, (y - lastY) / d, 2);
        }
        lastX = x;
        lastY = y;
      }
      case A_UP -> {
        if (tracker == null) return true;
        tracker.addMovement(e);
        float x = e.getX() / d, y = e.getY() / d;
        if (scrolling) {
          page.scroll(x, y, 0, 0, 3);
          tracker.computeCurrentVelocity(1000, vc.getScaledMaximumFlingVelocity());
          float vx = tracker.getXVelocity(), vy = tracker.getYVelocity();
          if (Math.hypot(vx, vy) >= vc.getScaledMinimumFlingVelocity()) page.fling(x, y, vx / d, vy / d);
        } else {
          boolean second = e.getEventTime() - lastTapTime <= DOUBLE_TAP_MS && Math.hypot(x - lastTapX, y - lastTapY) <= DOUBLE_TAP_CSS_PX;
          int count = second ? 2 : 1;
          page.mouse(0, x, y, count);
          page.mouse(1, x, y, count);
          lastTapTime = second ? Long.MIN_VALUE : e.getEventTime();
          lastTapX = x;
          lastTapY = y;
        }
        end();
      }
      case A_CANCEL -> {
        if (scrolling) page.scroll(lastX / d, lastY / d, 0, 0, 3);
        end();
      }
      default -> {}
    }
    return true;
  }

  private void end() {
    scrolling = false;
    if (tracker != null) {
      tracker.recycle();
      tracker = null;
    }
  }

  /** The wheel (and a trackpad's two-finger scroll): scroll events at the pointer. */
  boolean generic(MotionEvent e) {
    if (e.getActionMasked() != MotionEvent.ACTION_SCROLL || !e.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)) return false;
    float d = density();
    ViewConfiguration vc = ViewConfiguration.get(view.getContext());
    float v = vc.getScaledVerticalScrollFactor(), h = vc.getScaledHorizontalScrollFactor();
    if (v <= 0) v = 16 * d;
    if (h <= 0) h = 16 * d;
    // A positive vertical axis scrolls up (the content moves down); a positive horizontal one scrolls right.
    float dy = e.getAxisValue(MotionEvent.AXIS_VSCROLL) * v / d;
    float dx = -e.getAxisValue(MotionEvent.AXIS_HSCROLL) * h / d;
    if (dx == 0 && dy == 0) return false;
    page.scroll(e.getX() / d, e.getY() / d, dx, dy, 0);
    return true;
  }

  // ---------------------------------------------------------------- keys and text

  /** The Mac's key code for an Android one, or -1: the keys that are not characters. */
  private static int macKeyCode(int keyCode) {
    return switch (keyCode) {
      case K_DEL -> 51;
      case K_FORWARD_DEL -> 117;
      case K_ENTER, K_NUMPAD_ENTER -> 36;
      case K_TAB -> 48;
      case K_ESCAPE -> 53;
      case K_DPAD_LEFT -> 123;
      case K_DPAD_RIGHT -> 124;
      case K_DPAD_DOWN -> 125;
      case K_DPAD_UP -> 126;
      case K_MOVE_HOME -> 115;
      case K_MOVE_END -> 119;
      case K_PAGE_UP -> 116;
      case K_PAGE_DOWN -> 121;
      default -> -1;
    };
  }

  private static String macKeyChars(int keyCode) {
    return switch (keyCode) {
      case K_DEL -> "\u007f";
      case K_FORWARD_DEL -> "\uF728";
      case K_ENTER, K_NUMPAD_ENTER -> "\r";
      case K_TAB -> "\t";
      case K_ESCAPE -> "\u001b";
      case K_DPAD_LEFT -> "\uF702";
      case K_DPAD_RIGHT -> "\uF703";
      case K_DPAD_DOWN -> "\uF701";
      case K_DPAD_UP -> "\uF700";
      case K_MOVE_HOME -> "\uF729";
      case K_MOVE_END -> "\uF72B";
      case K_PAGE_UP -> "\uF72C";
      case K_PAGE_DOWN -> "\uF72D";
      default -> "";
    };
  }

  private static int modifiers(KeyEvent e) {
    return (e.isShiftPressed() ? SHIFT : 0) | (e.isCtrlPressed() ? CONTROL : 0) | (e.isAltPressed() ? OPTION : 0)
        | (e.isMetaPressed() ? COMMAND : 0);
  }

  /** A key event for a focused WebView; false when the page does not take it (the view's usual handling goes on). */
  boolean key(KeyEvent e) {
    int mac = macKeyCode(e.getKeyCode());
    int unicode = 0;
    if (mac < 0) {
      if (e.isCtrlPressed() || e.isAltPressed() || e.isMetaPressed()) return false;
      unicode = e.getUnicodeChar();
      if (unicode == 0 || (unicode & android.view.KeyCharacterMap.COMBINING_ACCENT) != 0) return false;
    }
    if (e.getAction() == KeyEvent.ACTION_DOWN) {
      if (mac >= 0) page.key(mac, macKeyChars(e.getKeyCode()), modifiers(e));
      else page.insertText(new String(Character.toChars(unicode)));
    }
    return e.getAction() != KeyEvent.ACTION_MULTIPLE;
  }

  private void press(int keyCode, int times) {
    for (int i = 0; i < times; i++) page.key(macKeyCode(keyCode), macKeyChars(keyCode), 0);
  }

  // ---------------------------------------------------------------- the soft keyboard's connection

  InputConnection connection(EditorInfo outAttrs) {
    outAttrs.inputType = InputType.TYPE_CLASS_TEXT;
    outAttrs.imeOptions = EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_FULLSCREEN;
    return new Connection();
  }

  /** Text the keyboard commits is inserted into the focused element; composing text is replaced as it changes. */
  private final class Connection extends BaseInputConnection {
    private int composing;

    Connection() {
      super(view, false);
    }

    private void replaceComposing(CharSequence text) {
      press(K_DEL, composing);
      composing = text.length();
      if (composing > 0) page.insertText(text.toString());
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
      replaceComposing(text);
      return true;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
      replaceComposing(text);
      composing = 0;
      return true;
    }

    @Override
    public boolean finishComposingText() {
      composing = 0;
      return true;
    }

    @Override
    public boolean deleteSurroundingText(int before, int after) {
      press(K_DEL, before);
      press(K_FORWARD_DEL, after);
      return true;
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
      return key(event);
    }

    @Override
    public boolean performEditorAction(int actionCode) {
      press(K_ENTER, 1);
      return true;
    }
  }
}
