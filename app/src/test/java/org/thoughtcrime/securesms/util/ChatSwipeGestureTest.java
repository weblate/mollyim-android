/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.util;

import android.view.View;

import androidx.core.graphics.Insets;
import androidx.recyclerview.widget.ItemTouchHelper;

import org.junit.Test;

import static androidx.recyclerview.widget.ItemTouchHelper.LEFT;
import static androidx.recyclerview.widget.ItemTouchHelper.RIGHT;
import static org.junit.Assert.assertEquals;

public class ChatSwipeGestureTest {
  private final ChatSwipeGesture gesture = new ChatSwipeGesture();

  @Test
  public void replyMirrorsBothDirectionsInRtl() {
    assertEquals(relative(RIGHT, View.LAYOUT_DIRECTION_LTR), gesture.replyDirections(false));
    assertEquals(relative(LEFT, View.LAYOUT_DIRECTION_RTL), gesture.replyDirections(false));
    assertEquals(relative(LEFT, View.LAYOUT_DIRECTION_LTR), gesture.replyDirections(true));
    assertEquals(relative(RIGHT, View.LAYOUT_DIRECTION_RTL), gesture.replyDirections(true));
  }

  @Test
  public void onlyDownsInsideThePhysicalBackInsetsBlockReply() {
    Insets edges = Insets.of(20, 0, 30, 0);
    gesture.onDown(119.5f, 100, 400, edges);
    assertEquals(0, gesture.replyDirections(false));
    assertEquals(0, gesture.replyDirections(true));

    gesture.onDown(120, 100, 400, edges);
    assertEquals(ItemTouchHelper.END, gesture.replyDirections(false));
    gesture.onDown(469.5f, 100, 400, edges);
    assertEquals(ItemTouchHelper.START, gesture.replyDirections(true));

    gesture.onDown(470, 100, 400, edges);
    assertEquals(0, gesture.replyDirections(false));
    assertEquals(0, gesture.replyDirections(true));
  }

  @Test
  public void noHorizontalInsetsRestoreSwipesToTheEdges() {
    gesture.onDown(0, 0, 400, Insets.of(20, 0, 0, 0));
    assertEquals(0, gesture.replyDirections(false));
    gesture.onDown(0, 0, 400, Insets.NONE);
    assertEquals(ItemTouchHelper.END, gesture.replyDirections(false));
    gesture.onDown(399, 0, 400, Insets.of(0, 30, 0, 50));
    assertEquals(ItemTouchHelper.START, gesture.replyDirections(true));
  }

  private static int relative(int physicalDirection, int layoutDirection) {
    return ItemTouchHelper.Callback.convertToRelativeDirection(physicalDirection, layoutDirection);
  }
}
