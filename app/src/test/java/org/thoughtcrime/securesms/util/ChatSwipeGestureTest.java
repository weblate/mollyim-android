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
    gesture.onDown(9.5f, 10, 400, edges);
    assertEquals(0, gesture.replyDirections(false));
    assertEquals(0, gesture.replyDirections(true));

    gesture.onDown(10, 10, 400, edges);
    assertEquals(ItemTouchHelper.END, gesture.replyDirections(false));
    gesture.onDown(269.5f, 100, 400, edges);
    assertEquals(ItemTouchHelper.START, gesture.replyDirections(true));

    gesture.onDown(270, 100, 400, edges);
    assertEquals(0, gesture.replyDirections(false));
    assertEquals(0, gesture.replyDirections(true));
  }

  @Test
  public void missingWindowWidthDoesNotReserveAnEdge() {
    gesture.onDown(0, 0, 0, Insets.of(20, 0, 30, 0));
    assertEquals(ItemTouchHelper.END, gesture.replyDirections(false));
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

  @Test
  public void disablingInboxArchiveKeepsUnarchiveInBothLayouts() {
    assertEquals(0, gesture.archiveDirections(false, false));
    for (int end : new int[] {relative(RIGHT, View.LAYOUT_DIRECTION_LTR), relative(LEFT, View.LAYOUT_DIRECTION_RTL)}) {
      assertEquals(end, gesture.archiveDirections(false, true));
      assertEquals(end, gesture.archiveDirections(true, false));
    }
  }

  @Test
  public void archiveAndUnarchiveYieldToBackFromEitherEdge() {
    Insets edges = Insets.of(20, 0, 30, 0);
    for (int downX : new int[] {0, 399}) {
      gesture.onDown(downX, 0, 400, edges);
      assertEquals(0, gesture.archiveDirections(false, true));
      assertEquals(0, gesture.archiveDirections(true, false));
    }
    gesture.onDown(200, 0, 400, edges);
    assertEquals(ItemTouchHelper.END, gesture.archiveDirections(false, true));
  }

  private static int relative(int physicalDirection, int layoutDirection) {
    return ItemTouchHelper.Callback.convertToRelativeDirection(physicalDirection, layoutDirection);
  }
}
