/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.util;

import android.app.Application;
import android.graphics.Insets;
import android.view.MotionEvent;
import android.view.WindowInsets;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35)
public class ChatSwipeTouchTest {
  private final ChatSwipeGesture gesture = new ChatSwipeGesture();

  @Test
  public void observesWithoutInterceptingAndKeepsTheDownDecisionThroughRelease() {
    RecyclerView list = new RecyclerView(RuntimeEnvironment.getApplication()) {
      @Override
      public WindowInsets getRootWindowInsets() {
        return new WindowInsets.Builder().setInsets(WindowInsets.Type.systemGestures(), Insets.of(20, 0, 30, 0)).build();
      }
    };
    list.layout(0, 0, 400, 200);

    observe(list, MotionEvent.ACTION_DOWN, 10);
    observe(list, MotionEvent.ACTION_MOVE, 200);
    observe(list, MotionEvent.ACTION_CANCEL, 200);
    assertEquals(0, gesture.replyDirections(false));

    observe(list, MotionEvent.ACTION_DOWN, 200);
    observe(list, MotionEvent.ACTION_MOVE, 390);
    observe(list, MotionEvent.ACTION_UP, 390);
    assertEquals(ItemTouchHelper.START, gesture.replyDirections(true));

    observe(list, MotionEvent.ACTION_DOWN, 390);
    observe(list, MotionEvent.ACTION_UP, 200);
    assertEquals(0, gesture.replyDirections(true));
  }

  private void observe(RecyclerView list, int action, float x) {
    MotionEvent event = MotionEvent.obtain(0, 0, action, x, 50, 0);
    try {
      assertFalse(gesture.onInterceptTouchEvent(list, event));
    } finally {
      event.recycle();
    }
  }
}
