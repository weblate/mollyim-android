/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.util;

import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

/** Observe the initial touch before ItemTouchHelper decides whether to take a swipe. */
public final class ChatSwipeGesture extends RecyclerView.SimpleOnItemTouchListener {
  private final int[] listLocation = new int[2];
  private boolean startedAtSystemEdge;
  private boolean archiveCancelled;

  public void attachArchive(@NonNull RecyclerView list, @NonNull ItemTouchHelper helper, @NonNull Class<? extends View> rowType) {
    list.addOnItemTouchListener(this);
    helper.attachToRecyclerView(list);

    // ItemTouchHelper can still commit by distance on CANCEL. Observe it before RecyclerView
    // forwards it to the active helper, which rechecks the allowed directions on release.
    list.setOnTouchListener((view, event) -> {
      if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) archiveCancelled = true;
      return false;
    });

    // Give ItemTouchHelper first refusal. A rejected horizontal drag would otherwise click the row.
    int slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
    list.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
      private float downX, downY;
      private boolean tracking;

      @Override
      public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent event) {
        switch (event.getActionMasked()) {
          case MotionEvent.ACTION_DOWN:
            downX = event.getX();
            downY = event.getY();
            tracking = rowType.isInstance(rv.findChildViewUnder(downX, downY));
            break;
          case MotionEvent.ACTION_MOVE:
            if (tracking) {
              float dx = Math.abs(event.getX() - downX);
              float dy = Math.abs(event.getY() - downY);
              if (dx > slop && dx > dy) return true;
              if (dy > slop) tracking = false;
            }
            break;
          default:
            tracking = false;
        }
        return false;
      }
    });
  }

  @Override
  public boolean onInterceptTouchEvent(@NonNull RecyclerView list, @NonNull MotionEvent event) {
    // ItemTouchHelper can recheck directions on release. Keep the decision until the next down.
    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
      archiveCancelled = false;
      if (Build.VERSION.SDK_INT < 29) return false;
      WindowInsetsCompat window = ViewCompat.getRootWindowInsets(list);
      Insets gestures = window == null ? Insets.NONE : window.getInsets(WindowInsetsCompat.Type.systemGestures());
      list.getLocationInWindow(listLocation);
      onDown(event.getX(), listLocation[0], list.getRootView().getWidth(), gestures);
    }
    return false;
  }

  void onDown(float localX, int listLeft, int width, @NonNull Insets gestures) {
    // Back gestures belong to the physical window edges, even when the list is in a narrower pane.
    float x = localX + listLeft;
    startedAtSystemEdge = width > 0 && ((gestures.left > 0 && x < gestures.left) ||
                                       (gestures.right > 0 && x >= width - gestures.right));
  }

  public int replyDirections(boolean towardStart) {
    if (startedAtSystemEdge) return 0;
    return towardStart ? ItemTouchHelper.START : ItemTouchHelper.END;
  }

  public int archiveDirections(boolean archived, boolean swipeToArchiveEnabled) {
    if (archiveCancelled || startedAtSystemEdge || (!archived && !swipeToArchiveEnabled)) return 0;
    return ItemTouchHelper.END;
  }
}
