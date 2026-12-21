package dev.apksim;

import android.os.ResultReceiver;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import java.lang.ref.WeakReference;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputMethodManager;

/**
 * The input method connection an editor view has on a device. There the system, told by {@code restartInput} or
 * {@code showSoftInput} that a view takes text, asks the view for its {@code InputConnection}
 * ({@code onCreateInputConnection}) and from then on {@code isAcceptingText()} is true. Robolectric's manager does
 * neither, so an app that sends hardware keys to its own text plugin only while the manager accepts text (Flutter's
 * {@code TextInputPlugin.handleKeyEvent}) never got a typed character: `type` reached the view as key events and went
 * nowhere. The connection is created, not driven: there is no input method to commit text through it, and key events
 * still take the path they always did (TextView and Compose handle theirs themselves). The view needs to be an editor
 * or hold the focus: Flutter's view does not call itself an editor ({@code onCheckIsTextEditor}) but its connection is
 * the one its plugin types through.
 *
 * <p>A view that already has a connection keeps it across a {@code showSoftInput}, as on a device, where only a change
 * of the served view or {@code restartInput} starts input again.
 */
@Implements(InputMethodManager.class)
public class ShadowSimInputMethodManager extends ShadowInputMethodManager {
  /** The view that last started input. Weak: the manager does not keep a closed screen alive. */
  private static volatile WeakReference<View> served = new WeakReference<>(null);
  /** Whether that view's onCreateInputConnection answered with a connection. */
  private static volatile boolean connected;

  @Implementation
  @Override
  protected void restartInput(View view) {
    super.restartInput(view);
    // A device's manager restarts only the view it serves, or one with the focus: TextView calls this unasked from
    // setEnabled, setInputType and setKeyListener, which must not take input from the view typing now.
    if (view == null || (view != served.get() && !view.hasFocus())) return;
    startInput(view);
  }

  @Implementation
  @Override
  protected boolean showSoftInput(View view, int flags) {
    boolean shown = super.showSoftInput(view, flags);
    startInputIfNeeded(view);
    return shown;
  }

  @Implementation(minSdk = 34)
  @Override
  protected boolean showSoftInput(View view, @ClassName("android.view.inputmethod.ImeTracker$Token") Object statsToken,
      int flags, ResultReceiver resultReceiver, int reason) {
    boolean shown = super.showSoftInput(view, statsToken, flags, resultReceiver, reason);
    startInputIfNeeded(view);
    return shown;
  }

  @Implementation
  protected boolean isAcceptingText() {
    View view = served.get();
    // The connection ends with the focus: once the served view has lost it, typing goes elsewhere, as on a device.
    return connected && view != null && view.isAttachedToWindow() && view.hasFocus();
  }

  private static void startInputIfNeeded(View view) {
    if (view != null && served.get() == view && connected && view.isAttachedToWindow()) return;
    startInput(view);
  }

  private static void startInput(View view) {
    if (view == null || !view.isAttachedToWindow() || !(view.onCheckIsTextEditor() || view.hasFocus())) {
      served = new WeakReference<>(null);
      connected = false;
      return;
    }
    EditorInfo info = new EditorInfo();
    info.packageName = view.getContext().getPackageName();
    info.fieldId = view.getId();
    served = new WeakReference<>(view);
    connected = view.onCreateInputConnection(info) != null;
  }
}
