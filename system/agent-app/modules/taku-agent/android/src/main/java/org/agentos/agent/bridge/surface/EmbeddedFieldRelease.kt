package org.agentos.agent.bridge.surface

/**
 * Blurs the embedded -1 field when Home says the keyboard is gone or refused ([EmbeddedSurface.clearInputFocus]).
 *
 * Blurring alone is not enough. `View.clearFocus` leaves the input method bound to the view it was serving: the
 * keyboard stays up and keeps committing text into the now unfocused field through its InputConnection, while every
 * key event it sends (Backspace / `KEYCODE_DEL` from IMEs such as WeType, digits, Enter) is dispatched through the
 * view tree to the focused view, of which there is none, and is dropped. On device this read as "text can be typed
 * into the -1 composer but never deleted". So the keyboard is always detached from the window in the same step:
 * after a release the field is either focused with its keyboard or blurred without one, never half of each.
 *
 * Pure order of operations behind [Window], so JVM tests pin it without an Android view tree.
 */
internal object EmbeddedFieldRelease {
  interface Window {
    /** A view inside the embedded window holds focus. */
    fun hasFocusedView(): Boolean
    /** Clears that focus without letting it move to another view of the window. */
    fun clearFocusedView()
    /** Detaches and hides the soft keyboard of the embedded window. */
    fun hideSoftInput()
  }

  fun release(window: Window) {
    if (window.hasFocusedView()) runCatching { window.clearFocusedView() }
    // Even with nothing focused: a field blurred earlier may have left the keyboard bound to it.
    runCatching { window.hideSoftInput() }
  }
}
