/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.util;

import android.os.Build;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

/** Observe the initial touch before ItemTouchHelper decides whether to take a swipe. */
public final class ChatSwipeGesture extends RecyclerView.SimpleOnItemTouchListener {
  private final int[] rootLocation = new int[2];
  private boolean startedAtSystemEdge;

  @Override
  public boolean onInterceptTouchEvent(@NonNull RecyclerView list, @NonNull MotionEvent event) {
    if (event.getActionMasked() == MotionEvent.ACTION_DOWN && Build.VERSION.SDK_INT >= 29) {
      WindowInsetsCompat window = ViewCompat.getRootWindowInsets(list);
      Insets gestures = window == null ? Insets.NONE : window.getInsets(WindowInsetsCompat.Type.systemGestures());
      View root = list.getRootView();
      root.getLocationOnScreen(rootLocation);
      onDown(event.getRawX(), rootLocation[0], root.getWidth(), gestures);
    }
    return false;
  }

  void onDown(float rawX, int rootLeft, int width, @NonNull Insets gestures) {
    // Back gestures belong to the physical window edges, even when the list is in a narrower pane.
    float x = rawX - rootLeft;
    startedAtSystemEdge = (gestures.left > 0 && x < gestures.left) ||
                          (gestures.right > 0 && x >= width - gestures.right);
  }

  public int replyDirections(boolean towardStart) {
    if (startedAtSystemEdge) return 0;
    return towardStart ? ItemTouchHelper.START : ItemTouchHelper.END;
  }
}
