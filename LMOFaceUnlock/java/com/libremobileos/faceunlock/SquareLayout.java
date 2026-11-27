/*
 * Copyright (C) 2026 The LibreMobileOS Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.libremobileos.faceunlock;

import android.content.Context;
import android.util.AttributeSet;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ScrollView;

/**
 * A square as large as the space allows, up to 288dp. Inside a ScrollView, which doesn't limit
 * the height, it shrinks until the scroll view's content fits.
 */
public class SquareLayout extends FrameLayout {
    private static final int MAX_SIZE_DP = 288;
    private static final int MIN_SIZE_DP = 160;

    private int mFitSize = Integer.MAX_VALUE;

    public SquareLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    /** Grows back up to the largest size that fits, after the content above it changed. */
    public void refit() {
        mFitSize = Integer.MAX_VALUE;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int size = Math.min(dp(MAX_SIZE_DP), MeasureSpec.getSize(widthMeasureSpec));
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            size = Math.min(size, MeasureSpec.getSize(heightMeasureSpec));
        }
        size = Math.min(size, mFitSize);
        final int spec = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
        super.onMeasure(spec, spec);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        final ScrollView scroll = findScrollView();
        if (scroll == null || scroll.getChildCount() == 0) return;
        final int visible = scroll.getHeight() - scroll.getPaddingTop() - scroll.getPaddingBottom();
        final int overflow = scroll.getChildAt(0).getHeight() - visible;
        if (overflow <= 0) return;
        final int fit = Math.max(dp(MIN_SIZE_DP), getHeight() - overflow);
        if (fit < getHeight()) {
            mFitSize = fit;
            post(this::requestLayout);
        }
    }

    private ScrollView findScrollView() {
        for (ViewParent parent = getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof ScrollView) return (ScrollView) parent;
        }
        return null;
    }

    private int dp(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }
}
