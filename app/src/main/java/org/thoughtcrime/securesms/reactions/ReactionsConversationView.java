package org.thoughtcrime.securesms.reactions;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;


import org.signal.core.models.recipients.RecipientId;
import org.signal.core.ui.util.ThemeUtil;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.components.emoji.EmojiImageView;
import org.thoughtcrime.securesms.database.model.ReactionRecord;
import org.thoughtcrime.securesms.flags.CollieFlags;
import org.thoughtcrime.securesms.recipients.Recipient;
import org.signal.core.ui.util.ViewUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class ReactionsConversationView extends LinearLayout {

  // Normally 6dp, but we have 1dp left+right margin on the pills themselves
  private static final int OUTER_MARGIN         = ViewUtil.dpToPx(5);
  private static final int ROW_SPACING          = ViewUtil.dpToPx(4);
  private static final int DEFAULT_TOP_MARGIN   = ViewUtil.dpToPx(-4);
  private static final int CLEAR_TOP_MARGIN     = ViewUtil.dpToPx(2);

  private boolean              outgoing;
  private List<ReactionRecord> records;
  private @Nullable RecipientId messageSenderId;
  private int                  bubbleWidth;
  private int                  maxAvailableWidth;
  private boolean              isSettingBubbleWidth;
  private @Nullable ExpandedReactionsHelper.FlowLayoutResult lastFlowLayout;

  public ReactionsConversationView(Context context) {
    super(context);
    init(null);
  }

  public ReactionsConversationView(Context context, @Nullable AttributeSet attrs) {
    super(context, attrs);
    init(attrs);
  }

  private void init(@Nullable AttributeSet attrs) {
    records = new ArrayList<>();

    if (attrs != null) {
      TypedArray typedArray = getContext().getTheme().obtainStyledAttributes(attrs, R.styleable.ReactionsConversationView, 0, 0);
      outgoing = typedArray.getBoolean(R.styleable.ReactionsConversationView_rcv_outgoing, false);
      typedArray.recycle();
    }
  }

  public void clear() {
    this.records.clear();
    this.messageSenderId = null;
    this.bubbleWidth = 0;
    this.lastFlowLayout = null;
    removeAllViews();
  }

  public void setMaxAvailableWidth(int maxAvailableWidth) {
    if (this.maxAvailableWidth != maxAvailableWidth) {
      this.maxAvailableWidth = Math.max(0, maxAvailableWidth);
      if (!isInLayout()) {
        requestLayout();
      }
    }
  }

  public void setAvoidOverlapTopMargin(boolean avoidOverlap) {
    if (!CollieFlags.INSTANCE.getExpandedMessageReactions()) {
      return;
    }
    MarginLayoutParams params = getMarginLayoutParams();
    int desiredTopMargin = avoidOverlap ? CLEAR_TOP_MARGIN : DEFAULT_TOP_MARGIN;
    if (params.topMargin != desiredTopMargin) {
      params.topMargin = desiredTopMargin;
      if (!isInLayout()) {
        requestLayout();
      }
    }
  }

  @Override
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    if (!CollieFlags.INSTANCE.getExpandedMessageReactions()) {
      super.onMeasure(widthMeasureSpec, heightMeasureSpec);
      return;
    }

    int childCount = getChildCount();
    if (childCount == 0) {
      lastFlowLayout = null;
      setMeasuredDimension(
          resolveSize(getPaddingLeft() + getPaddingRight(), widthMeasureSpec),
          resolveSize(getPaddingTop() + getPaddingBottom(), heightMeasureSpec)
      );
      return;
    }

    int horizontalPadding = getPaddingLeft() + getPaddingRight();
    int verticalPadding   = getPaddingTop() + getPaddingBottom();

    int widthMode = MeasureSpec.getMode(widthMeasureSpec);
    int availableWidth = widthMode == MeasureSpec.UNSPECIFIED
                         ? Integer.MAX_VALUE
                         : Math.max(0, MeasureSpec.getSize(widthMeasureSpec) - horizontalPadding);

    if (maxAvailableWidth > 0 && availableWidth > maxAvailableWidth) {
      availableWidth = maxAvailableWidth;
    }

    List<ExpandedReactionsHelper.FlowChildSize> childSizes = new ArrayList<>(childCount);
    int unspecifiedSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

    for (int i = 0; i < childCount; i++) {
      View child = getChildAt(i);
      MarginLayoutParams lp = (MarginLayoutParams) child.getLayoutParams();
      int childWidthSpec = getChildMeasureSpec(unspecifiedSpec, 0, lp.width);
      int childHeightSpec = getChildMeasureSpec(unspecifiedSpec, 0, lp.height);
      child.measure(childWidthSpec, childHeightSpec);
      childSizes.add(new ExpandedReactionsHelper.FlowChildSize(
          child.getMeasuredWidth(),
          child.getMeasuredHeight(),
          lp.getMarginStart(),
          lp.getMarginEnd()
      ));
    }

    ExpandedReactionsHelper.FlowLayoutResult layout = ExpandedReactionsHelper.computeFlowLayout(
        childSizes,
        availableWidth,
        ROW_SPACING,
        outgoing,
        ViewUtil.isLtr(this)
    );
    lastFlowLayout = layout;

    setMeasuredDimension(
        resolveSize(layout.getWidth() + horizontalPadding, widthMeasureSpec),
        resolveSize(layout.getHeight() + verticalPadding, heightMeasureSpec)
    );
  }

  @Override
  protected void onLayout(boolean changed, int l, int t, int r, int b) {
    if (!CollieFlags.INSTANCE.getExpandedMessageReactions()) {
      super.onLayout(changed, l, t, r, b);
      return;
    }

    int childCount = getChildCount();
    if (childCount == 0) {
      return;
    }

    int paddingLeft = getPaddingLeft();
    int paddingTop  = getPaddingTop();
    int availableWidth = Math.max(0, (r - l) - paddingLeft - getPaddingRight());

    ExpandedReactionsHelper.FlowLayoutResult layout = lastFlowLayout;
    if (layout == null || layout.getPlacements().size() != childCount || layout.getWidth() > availableWidth) {
      List<ExpandedReactionsHelper.FlowChildSize> childSizes = new ArrayList<>(childCount);
      for (int i = 0; i < childCount; i++) {
        View child = getChildAt(i);
        MarginLayoutParams lp = (MarginLayoutParams) child.getLayoutParams();
        childSizes.add(new ExpandedReactionsHelper.FlowChildSize(
            child.getMeasuredWidth(),
            child.getMeasuredHeight(),
            lp.getMarginStart(),
            lp.getMarginEnd()
        ));
      }
      layout = ExpandedReactionsHelper.computeFlowLayout(
          childSizes,
          availableWidth,
          ROW_SPACING,
          outgoing,
          ViewUtil.isLtr(this)
      );
      lastFlowLayout = layout;
    }

    List<ExpandedReactionsHelper.FlowPlacement> placements = layout.getPlacements();
    for (int i = 0; i < childCount; i++) {
      View child = getChildAt(i);
      ExpandedReactionsHelper.FlowPlacement placement = placements.get(i);
      child.layout(
          paddingLeft + placement.getLeft(),
          paddingTop + placement.getTop(),
          paddingLeft + placement.getRight(),
          paddingTop + placement.getBottom()
      );
    }
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldw, int oldh) {
    if (w != oldw && !isSettingBubbleWidth) {
      int bubbleWidth = this.bubbleWidth;
      this.bubbleWidth = -1;

      setBubbleWidth(bubbleWidth);
    }
  }

  public boolean setBubbleWidth(int bubbleWidth) {
    if (bubbleWidth == this.bubbleWidth || getChildCount() == 0) {
      return false;
    }

    isSettingBubbleWidth = true;
    try {
      this.bubbleWidth = bubbleWidth;

      for (int i = 0; i < getChildCount(); i++) {
        View pill = getChildAt(i);
        pill.setVisibility(bubbleWidth == 0 ? INVISIBLE : VISIBLE);
      }

      int savedMaxAvailableWidth = this.maxAvailableWidth;
      int railWidth;
      if (CollieFlags.INSTANCE.getExpandedMessageReactions()) {
        this.maxAvailableWidth = 0;
        measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        railWidth = getMeasuredWidth();
        this.maxAvailableWidth = savedMaxAvailableWidth;
        this.lastFlowLayout = null;
      } else {
        measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        railWidth = getMeasuredWidth();
      }

      if (railWidth < (bubbleWidth - OUTER_MARGIN)) {
        int margin = (bubbleWidth - railWidth - OUTER_MARGIN);

        if (outgoing) {
          setEndMargin(margin);
        } else {
          setStartMargin(margin);
        }
      } else {
        if (outgoing) {
          setEndMargin(OUTER_MARGIN);
        } else {
          setStartMargin(OUTER_MARGIN);
        }
      }

      if (!isInLayout()) {
        requestLayout();
      }

      return true;
    } finally {
      isSettingBubbleWidth = false;
    }
  }

  public boolean setReactions(@NonNull List<ReactionRecord> records) {
    return setReactions(records, null);
  }

  public boolean setReactions(@NonNull List<ReactionRecord> records, @Nullable RecipientId messageSenderId) {
    if (records.equals(this.records) && Objects.equals(messageSenderId, this.messageSenderId)) {
      return false;
    }

    bubbleWidth = -1;
    lastFlowLayout = null;
    this.records.clear();
    this.records.addAll(records);
    this.messageSenderId = messageSenderId;

    List<ExpandedReactionsHelper.ReactionPillModel> reactions = ExpandedReactionsHelper.buildSortedReactionPills(
        records,
        Recipient.self().getId(),
        messageSenderId,
        CollieFlags.INSTANCE.getExpandedMessageReactions()
    );

    removeAllViews();

    for (ExpandedReactionsHelper.ReactionPillModel reaction : reactions) {
      View pill = buildPill(getContext(), this, reaction);
      addView(pill);
    }

    return true;
  }

  private void setStartMargin(int margin) {
    MarginLayoutParams params = getMarginLayoutParams();
    params.setMarginStart(margin);
    if (ViewUtil.isLtr(this)) {
      params.leftMargin = margin;
    } else {
      params.rightMargin = margin;
    }
  }

  private void setEndMargin(int margin) {
    MarginLayoutParams params = getMarginLayoutParams();
    params.setMarginEnd(margin);
    if (ViewUtil.isLtr(this)) {
      params.rightMargin = margin;
    } else {
      params.leftMargin = margin;
    }
  }

  private @NonNull MarginLayoutParams getMarginLayoutParams() {
    return (MarginLayoutParams) getLayoutParams();
  }

  private static View buildPill(@NonNull Context context, @NonNull ViewGroup parent, @NonNull ExpandedReactionsHelper.ReactionPillModel reaction) {
    View           root      = LayoutInflater.from(context).inflate(R.layout.reactions_pill, parent, false);
    EmojiImageView emojiView = root.findViewById(R.id.reactions_pill_emoji);
    TextView       countView = root.findViewById(R.id.reactions_pill_count);
    View           spacer    = root.findViewById(R.id.reactions_pill_spacer);

    if (reaction.getDisplayEmoji() != null) {
      emojiView.setImageEmoji(reaction.getDisplayEmoji());

      if (reaction.getCount() > 1) {
        countView.setText(String.valueOf(reaction.getCount()));
      } else {
        countView.setVisibility(GONE);
        spacer.setVisibility(GONE);
      }
    } else {
      emojiView.setVisibility(GONE);
      spacer.setVisibility(GONE);
      countView.setText(context.getString(R.string.ReactionsConversationView_plus, reaction.getCount()));
    }

    if (CollieFlags.INSTANCE.getExpandedMessageReactions() && reaction.getMessageSenderReacted()) {
      root.setBackground(ContextCompat.getDrawable(context, R.drawable.collie_reaction_pill_background_message_sender));
      countView.setTextColor(ThemeUtil.getThemedColor(context, com.google.android.material.R.attr.colorOnSecondaryContainer));
    } else if (reaction.getUserWasSender()) {
      root.setBackground(ContextCompat.getDrawable(context, R.drawable.reaction_pill_background_selected));
      countView.setTextColor(ContextCompat.getColor(context, R.color.reactions_pill_selected_text_color));
    } else {
      root.setBackground(ContextCompat.getDrawable(context, R.drawable.reaction_pill_background));
    }

    return root;
  }
}
