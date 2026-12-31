/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.util;

import android.app.Activity;
import android.app.Application;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.shadows.ShadowLooper.idleMainLooper;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35)
public class ArchiveReleaseTest {
  private final ChatSwipeGesture gesture = new ChatSwipeGesture();
  private final ActivityController<Activity> activity = Robolectric.buildActivity(Activity.class).setup();
  private final RecyclerView list = new RecyclerView(activity.get());
  private int clicks;
  private int swipes;

  @After
  public void tearDown() {
    activity.close();
  }

  private void setUp(boolean enabled) {
    activity.get().setContentView(list);
    list.setLayoutManager(new LinearLayoutManager(list.getContext()));
    list.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
      @Override
      public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
        View row = new View(parent.getContext());
        row.setLayoutParams(new RecyclerView.LayoutParams(600, 150));
        row.setOnClickListener(v -> clicks++);
        return new RecyclerView.ViewHolder(row) {};
      }

      @Override
      public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {}

      @Override
      public int getItemCount() { return 12; }
    });
    ItemTouchHelper helper = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(0, 0) {
      @Override
      public int getSwipeDirs(RecyclerView rv, RecyclerView.ViewHolder holder) {
        return gesture.archiveDirections(false, enabled);
      }

      @Override
      public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) { return false; }

      @Override
      public void onSwiped(RecyclerView.ViewHolder holder, int direction) {}

      @Override
      public long getAnimationDuration(RecyclerView rv, int type, float dx, float dy) {
        if (type == ItemTouchHelper.ANIMATION_TYPE_SWIPE_SUCCESS) swipes++;
        return 175;
      }
    });
    gesture.attachArchive(list, helper, View.class);
    int spec = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY);
    list.measure(spec, spec);
    list.layout(0, 0, 600, 600);
  }

  @Test
  public void disabledDragDoesNotOpenConversation() {
    setUp(false);
    drag(MotionEvent.ACTION_UP);
    assertEquals(0, clicks);
    assertEquals(0, swipes);
  }

  @Test
  public void cancellingPastThresholdDoesNotArchive() {
    setUp(true);
    drag(MotionEvent.ACTION_CANCEL);
    assertEquals(0, swipes);
    drag(MotionEvent.ACTION_UP);
    assertEquals(1, swipes);
  }

  @Test
  public void rejectedDirectionDoesNotOpenConversation() {
    setUp(true);
    touch(MotionEvent.ACTION_DOWN, 520, 75);
    touch(MotionEvent.ACTION_MOVE, 180, 75);
    touch(MotionEvent.ACTION_UP, 100, 75);
    idleMainLooper();
    assertEquals(0, clicks);
    assertEquals(0, swipes);
  }

  @Test
  public void releasePastThresholdArchives() {
    setUp(true);
    drag(MotionEvent.ACTION_UP);
    assertEquals(1, swipes);
    assertEquals(0, clicks);
  }

  @Test
  public void tapsStillOpenConversation() {
    setUp(false);
    touch(MotionEvent.ACTION_DOWN, 100, 75);
    touch(MotionEvent.ACTION_UP, 102, 75);
    idleMainLooper();
    assertEquals(1, clicks);
  }

  @Test
  public void verticalDragsStillScroll() {
    setUp(false);
    touch(MotionEvent.ACTION_DOWN, 100, 500);
    touch(MotionEvent.ACTION_MOVE, 105, 350);
    touch(MotionEvent.ACTION_MOVE, 105, 200);
    touch(MotionEvent.ACTION_UP, 105, 100);
    assertTrue(list.computeVerticalScrollOffset() > 0);
  }

  private void drag(int release) {
    touch(MotionEvent.ACTION_DOWN, 100, 75);
    touch(MotionEvent.ACTION_MOVE, 180, 75);
    touch(MotionEvent.ACTION_MOVE, 520, 75);
    touch(release, 520, 75);
    idleMainLooper();
  }

  private void touch(int action, float x, float y) {
    MotionEvent event = MotionEvent.obtain(0, 0, action, x, y, 0);
    try {
      list.dispatchTouchEvent(event);
    } finally {
      event.recycle();
    }
  }
}
