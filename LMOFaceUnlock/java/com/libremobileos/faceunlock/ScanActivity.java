/*
 * Copyright 2023 LibreMobileOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.libremobileos.faceunlock;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.hardware.biometrics.BiometricFaceConstants;
import android.hardware.face.FaceManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;
import android.util.Pair;
import android.util.Size;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.google.android.material.button.MaterialButton;
import com.google.android.setupcompat.template.FooterBarMixin;
import com.google.android.setupcompat.template.FooterButton;
import com.google.android.setupdesign.GlifLayout;
import com.google.android.setupdesign.util.ThemeHelper;
import com.libremobileos.faceunlock.client.IEnrollmentCallback;
import com.libremobileos.yifan.face.FaceDataEncoder;
import com.libremobileos.yifan.face.FaceDetector;
import com.libremobileos.yifan.face.FaceFinder;
import com.libremobileos.yifan.face.FaceScanner;

import java.util.ArrayList;
import java.util.List;

public class ScanActivity extends CameraActivity {
    private static final String TAG = "FaceUnlockScan";

    // AI-based detector
    private FaceFinder faceRecognizer;
    // Simple view allowing us to draw a circle over the Preview
    private CircleOverlayView overlayView;
    // If we are waiting for a face to be added to knownFaces
    private long lastAdd;
    private final List<FaceScanner.Face> faces = new ArrayList<>();
    private TextView subText;
    private GlifLayout mLayout;
    private FooterBarMixin mFooter;

    // The HAL's side of the enrollment started below; set on the main thread.
    private IEnrollmentCallback mEnrollment;
    private String mScannedFace;
    private boolean mEnrolled;
    protected byte[] mToken;
    protected int mUserId;

    protected CancellationSignal mEnrollmentCancel;

    // Settings' BiometricEnrollBase.RESULT_FINISHED: ends the enrollment flow.
    private static final int RESULT_FINISHED = RESULT_FIRST_USER;

    public static final String EXTRA_KEY_CHALLENGE_TOKEN = "hw_auth_token";
    public static final String EXTRA_KEY_REQUIRE_VISION = "accessibility_vision";
    public static final String EXTRA_KEY_REQUIRE_DIVERSITY = "accessibility_diversity";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeHelper.trySetDynamicColor(this);
        if (ThemeHelper.shouldApplyGlifExpressiveStyle(getApplicationContext())) {
            ThemeHelper.trySetSuwTheme(this);
        }
        setContentView(R.layout.activity_enroll);
        connectToCam(findViewById(R.id.viewFinder));
        overlayView = findViewById(R.id.overlay);
        subText = findViewById(R.id.status);
        mLayout = findViewById(R.id.setup_wizard_layout);
        mFooter = mLayout.getMixin(FooterBarMixin.class);
        mFooter.setSecondaryButton(
                new FooterButton.Builder(this)
                        .setText(R.string.cancel)
                        .setListener(v -> finish())
                        .setButtonType(FooterButton.ButtonType.CANCEL)
                        .setTheme(R.style.SudGlifButton_Secondary)
                        .build());
        roundCorners(mFooter.getSecondaryButtonView());

        mToken = getIntent().getByteArrayExtra(EXTRA_KEY_CHALLENGE_TOKEN);
        mUserId = getIntent().getIntExtra(Intent.EXTRA_USER_ID, UserHandle.myUserId());


        if (mToken != null) {
            ArrayList<Integer> disabledFeatures = new ArrayList<>();
            if (!getIntent().getBooleanExtra(EXTRA_KEY_REQUIRE_DIVERSITY, true)) {
                disabledFeatures.add(BiometricFaceConstants.FEATURE_REQUIRE_REQUIRE_DIVERSITY);
            }
            if (!getIntent().getBooleanExtra(EXTRA_KEY_REQUIRE_VISION, true)) {
                disabledFeatures.add(BiometricFaceConstants.FEATURE_REQUIRE_ATTENTION);
            }
            final int[] disabledFeaturesArr = new int[disabledFeatures.size()];
            for (int i = 0; i < disabledFeatures.size(); i++) {
                disabledFeaturesArr[i] = disabledFeatures.get(i);
            }
            mEnrollmentCancel = new CancellationSignal();
            FaceRecognitionService.setEnrollmentListener(
                    callback -> runOnUiThread(() -> onEnrollmentStarted(callback)));
            FaceManager faceManager = getFaceManagerOrNull(this);
            assert faceManager != null;
            faceManager.enroll(
                    mUserId, mToken, mEnrollmentCancel, mEnrollmentCallback, disabledFeaturesArr);
        }
    }

    @SuppressLint("WrongConstant")
    public static FaceManager getFaceManagerOrNull(Context context) {
        if (context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_FACE)) {
            return (FaceManager) context.getSystemService("face");
        } else {
            return null;
        }
    }

    private final FaceManager.EnrollmentCallback mEnrollmentCallback =
            new FaceManager.EnrollmentCallback() {

                @Override
                public void onEnrollmentProgress(int remaining) {
                    if (remaining == 0 && !mEnrolled) {
                        mEnrolled = true;
                        showEnrollFinish();
                    }
                }

                @Override
                public void onEnrollmentHelp(int helpMsgId, CharSequence helpString) {}

                @Override
                public void onEnrollmentError(int errMsgId, CharSequence errString) {
                    Log.w(TAG, "Enrollment failed: " + errMsgId + " " + errString);
                    finish();
                }
            };

    private void onEnrollmentStarted(IEnrollmentCallback callback) {
        mEnrollment = callback;
        reportScans();
    }

    private void reportScans() {
        if (mEnrollment == null) return;
        try {
            if (mScannedFace != null) {
                mEnrollment.onFinished(mScannedFace);
            } else if (!faces.isEmpty()) {
                mEnrollment.onProgress(10 - faces.size());
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Can't reach the face HAL", e);
        }
    }

    private void showEnrollFinish() {
        setResult(RESULT_FINISHED);
        closeCamera();
        mLayout.setHeaderText(R.string.finish_title);
        mLayout.setDescriptionText(R.string.finish_description);
        subText.setVisibility(View.GONE);
        findViewById(R.id.preview).setVisibility(View.GONE);
        overlayView.setVisibility(View.GONE);
        findViewById(R.id.done_icon).setVisibility(View.VISIBLE);
        ((SquareLayout) findViewById(R.id.square)).refit();
        mFooter.getSecondaryButton().setVisibility(View.GONE);
        mFooter.setPrimaryButton(
                new FooterButton.Builder(this)
                        .setText(R.string.done)
                        .setListener(v -> finish())
                        .setButtonType(FooterButton.ButtonType.DONE)
                        .setTheme(R.style.SudGlifButton_Primary)
                        .build());
        final View done = mFooter.getPrimaryButtonView();
        roundCorners(done);
        if (done instanceof MaterialButton) {
            ((MaterialButton) done).setBackgroundTintList(
                    ColorStateList.valueOf(getColor(R.color.accent)));
            ((MaterialButton) done).setTextColor(getColor(R.color.on_accent));
            ((MaterialButton) done).setStrokeWidth(0);
        }
    }

    // Without partner config the expressive footer buttons keep Material's small corners and
    // no fill.
    private void roundCorners(View button) {
        if (button instanceof MaterialButton) {
            ((MaterialButton) button).setCornerRadius(getResources().getDimensionPixelSize(
                    R.dimen.sud_glif_expressive_footer_button_radius));
        }
    }

    @Override
    protected void onPause() {
        if (!mEnrolled && mEnrollmentCancel != null) {
            mEnrollmentCancel.cancel();
        }
        FaceRecognitionService.setEnrollmentListener(null);
        super.onPause();
        finish();
    }

    @Override
    protected void setupFaceRecognizer(final Size bitmapSize) {
        // Create AI-based face detection
        faceRecognizer =
                FaceFinder.create(
                        this,
                        0.6f, /* minimum confidence to consider object as face */
                        bitmapSize.getWidth(), /* bitmap width */
                        bitmapSize.getHeight(), /* bitmap height */
                        imageOrientation,
                        false,
                        false,
                        4);
    }

    @Override
    protected void processImage() {
        if (faces.size() == 10) {
            readyForNextImage();
            return;
        }

        // Return list of detected faces
        List<Pair<FaceDetector.Face, FaceScanner.Face>> data =
                faceRecognizer.process(getBitmap(), false);

        runOnUiThread(
                () -> {
                    if (data.size() > 1) {
                        if (lastAdd == -1) { // last frame had two faces too
                            subText.setText(R.string.found_2_faces);
                        }
                        lastAdd = -1;
                        readyForNextImage();
                        return;
                    } else if (lastAdd == -1) {
                        lastAdd = System.currentTimeMillis();
                    }
                    if (data.size() == 0) {
                        if (lastAdd == -2) { // last frame had 0 faces too
                            subText.setText(R.string.cant_find_face);
                        }
                        lastAdd = -2;
                        readyForNextImage();
                        return;
                    } else if (lastAdd == -2) {
                        lastAdd = System.currentTimeMillis();
                    }

                    Pair<FaceDetector.Face, FaceScanner.Face> face = data.get(0);

                    // Do we want to add a new face?
                    if (lastAdd + 1000 < System.currentTimeMillis()) {
                        lastAdd = System.currentTimeMillis();
                        if (face.second.getBrightnessHint() < 1) {
                            subText.setText(R.string.cant_scan_face);
                            readyForNextImage();
                            return;
                        } else {
                            subText.setText(R.string.scan_face_now);
                        }
                        faces.add(face.second);
                        overlayView.setPercentage(faces.size() * 10);
                        if (faces.size() == 10) {
                            mScannedFace =
                                    FaceDataEncoder.encode(
                                            faces.stream()
                                                    .map(FaceScanner.Face::getExtra)
                                                    .toArray(float[][]::new));
                        }
                        reportScans();
                    }

                    // Clean up
                    readyForNextImage();
                });
    }
}
