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

package com.libremobileos.faceunlock.server;

import android.content.Context;
import android.hardware.biometrics.common.ICancellationSignal;
import android.hardware.biometrics.common.OperationContext;
import android.hardware.biometrics.face.AcquiredInfo;
import android.hardware.biometrics.face.AuthenticationFrame;
import android.hardware.biometrics.face.BaseFrame;
import android.hardware.biometrics.face.EnrollmentStageConfig;
import android.hardware.biometrics.face.Error;
import android.hardware.biometrics.face.FaceEnrollOptions;
import android.hardware.biometrics.face.Feature;
import android.hardware.biometrics.face.ISession;
import android.hardware.biometrics.face.ISessionCallback;
import android.hardware.common.NativeHandle;
import android.hardware.keymaster.HardwareAuthToken;
import android.hardware.keymaster.HardwareAuthenticatorType;
import android.hardware.keymaster.Timestamp;
import android.os.Handler;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Slog;

import com.libremobileos.faceunlock.client.IAuthenticationCallback;
import com.libremobileos.faceunlock.client.IEnrollmentCallback;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

/** One user's session. Every call is handled on the HAL's thread. */
final class FaceSession extends ISession.Stub implements RecognitionConnection.Listener {
    private static final String TAG = "FaceUnlockSession";

    private static final long CHALLENGE_TIMEOUT_MS = 10 * 60_000;
    private static final long AUTH_TIMEOUT_MS = 10_000;
    // A face that doesn't match for this long (and this many frames) is a failed attempt.
    private static final long NO_MATCH_MS = 3_000;
    private static final int NO_MATCH_FRAMES = 6;

    private static final SecureRandom sRandom = new SecureRandom();

    private final Handler mHandler;
    private final FaceHal mHal;
    private final int mUserId;
    private final ISessionCallback mCb;
    private final FaceStore mStore;
    private final RecognitionConnection mConnection;
    private final Map<Long, Long> mChallenges = new HashMap<>();

    private Operation mOperation;

    FaceSession(Context context, Handler handler, FaceHal hal, int userId, ISessionCallback cb) {
        mHandler = handler;
        mHal = hal;
        mUserId = userId;
        mCb = cb;
        mStore = new FaceStore(userId);
        mConnection = new RecognitionConnection(context, handler, userId, this);
    }

    @Override
    public int getInterfaceVersion() {
        return this.VERSION;
    }

    @Override
    public String getInterfaceHash() {
        return this.HASH;
    }

    @Override
    public void generateChallenge() {
        mHandler.post(() -> {
            final long now = SystemClock.elapsedRealtime();
            mChallenges.values().removeIf(expiry -> expiry < now);
            long challenge;
            do {
                challenge = sRandom.nextLong();
            } while (challenge == 0 || mChallenges.containsKey(challenge));
            mChallenges.put(challenge, now + CHALLENGE_TIMEOUT_MS);
            final long generated = challenge;
            call(() -> mCb.onChallengeGenerated(generated));
        });
    }

    @Override
    public void revokeChallenge(long challenge) {
        mHandler.post(() -> {
            mChallenges.remove(challenge);
            call(() -> mCb.onChallengeRevoked(challenge));
        });
    }

    @Override
    public EnrollmentStageConfig[] getEnrollmentConfig(byte enrollmentType) {
        return new EnrollmentStageConfig[0];
    }

    @Override
    public ICancellationSignal enroll(HardwareAuthToken hat, byte type, byte[] features,
            NativeHandle previewSurface) {
        return startEnroll(hat, features);
    }

    @Override
    public ICancellationSignal enrollWithContext(HardwareAuthToken hat, byte type,
            byte[] features, NativeHandle previewSurface, OperationContext context) {
        return startEnroll(hat, features);
    }

    @Override
    public ICancellationSignal enrollWithOptions(FaceEnrollOptions options) {
        return startEnroll(options.hardwareAuthToken, options.features);
    }

    @Override
    public ICancellationSignal authenticate(long operationId) {
        return startAuthenticate();
    }

    @Override
    public ICancellationSignal authenticateWithContext(long operationId, OperationContext context) {
        return startAuthenticate();
    }

    @Override
    public ICancellationSignal detectInteraction() {
        return unsupported();
    }

    @Override
    public ICancellationSignal detectInteractionWithContext(OperationContext context) {
        return unsupported();
    }

    @Override
    public void enumerateEnrollments() {
        mHandler.post(() -> call(() -> mCb.onEnrollmentsEnumerated(enrollments())));
    }

    @Override
    public void removeEnrollments(int[] enrollmentIds) {
        mHandler.post(() -> {
            for (int id : enrollmentIds) {
                if (id == FaceStore.ENROLLMENT_ID) mStore.delete();
            }
            call(() -> mCb.onEnrollmentsRemoved(enrollmentIds));
        });
    }

    @Override
    public void getFeatures() {
        mHandler.post(() -> {
            // FaceGetFeatureClient expects REQUIRE_ATTENTION only, any other feature crashes it.
            final boolean attention = mStore.hasFace()
                    && mStore.isFeatureEnabled(Feature.REQUIRE_ATTENTION);
            call(() -> mCb.onFeaturesRetrieved(
                    attention ? new byte[] {Feature.REQUIRE_ATTENTION} : new byte[0]));
        });
    }

    @Override
    public void setFeature(HardwareAuthToken hat, byte feature, boolean enabled) {
        mHandler.post(() -> {
            if (!isCredentialToken(hat) || !mStore.hasFace()
                    || !mStore.setFeature(feature, enabled)) {
                call(() -> mCb.onError(Error.UNABLE_TO_PROCESS, 0));
                return;
            }
            call(() -> mCb.onFeatureSet(feature));
        });
    }

    @Override
    public void getAuthenticatorId() {
        mHandler.post(() -> call(() -> mCb.onAuthenticatorIdRetrieved(
                mStore.getAuthenticatorId())));
    }

    @Override
    public void invalidateAuthenticatorId() {
        mHandler.post(() -> {
            final long id = mStore.hasFace() ? mStore.newAuthenticatorId() : 0;
            call(() -> mCb.onAuthenticatorIdInvalidated(id));
        });
    }

    @Override
    public void resetLockout(HardwareAuthToken hat) {
        mHandler.post(() -> {
            if (!isCredentialToken(hat)) {
                call(() -> mCb.onError(Error.UNABLE_TO_PROCESS, 0));
                return;
            }
            mHal.getLockout(mUserId).reset();
            call(mCb::onLockoutCleared);
        });
    }

    @Override
    public void close() {
        mHandler.post(() -> {
            mOperation = null;
            mConnection.unbind();
            call(mCb::onSessionClosed);
        });
    }

    @Override
    public void onContextChanged(OperationContext context) {}

    @Override
    public void onServiceLost() {
        if (mOperation != null) finish(mOperation, () -> mCb.onError(Error.HW_UNAVAILABLE, 0));
    }

    private ICancellationSignal startEnroll(HardwareAuthToken hat, byte[] features) {
        final Operation op = new Operation();
        mHandler.post(() -> {
            if (!isCredentialToken(hat) || !mChallenges.containsKey(hat.challenge)) {
                Slog.w(TAG, "Enrollment without a valid token");
                call(() -> mCb.onError(Error.UNABLE_TO_PROCESS, 0));
                return;
            }
            start(op);
            mConnection.run(service -> call(() -> service.enroll(new IEnrollmentCallback.Stub() {
                @Override
                public void onProgress(int remaining) {
                    mHandler.post(() -> {
                        if (mOperation == op && remaining > 0) {
                            call(() -> mCb.onEnrollmentProgress(FaceStore.ENROLLMENT_ID,
                                    remaining));
                        }
                    });
                }

                @Override
                public void onFinished(String face) {
                    mHandler.post(() -> {
                        if (mOperation != op) return;
                        if (face == null || face.isEmpty() || !mStore.writeFace(face)) {
                            finish(op, () -> mCb.onError(Error.UNABLE_TO_PROCESS, 0));
                            return;
                        }
                        mStore.setFeatures(features, Feature.REQUIRE_ATTENTION);
                        mStore.newAuthenticatorId();
                        mHal.getLockout(mUserId).reset();
                        finish(op, () -> mCb.onEnrollmentProgress(FaceStore.ENROLLMENT_ID, 0));
                    });
                }
            })));
        });
        return op;
    }

    private ICancellationSignal startAuthenticate() {
        final Operation op = new Operation();
        mHandler.post(() -> {
            final FaceHal.Lockout lockout = mHal.getLockout(mUserId);
            if (lockout.isPermanent()) {
                call(mCb::onLockoutPermanent);
                return;
            }
            final long lockedFor = lockout.timedRemainingMs();
            if (lockedFor > 0) {
                call(() -> mCb.onLockoutTimed(lockedFor));
                return;
            }
            final String face = mStore.readFace();
            if (face == null) {
                call(() -> mCb.onError(Error.UNABLE_TO_PROCESS, 0));
                return;
            }
            start(op);
            onFrame(op, AcquiredInfo.START);
            mHandler.postDelayed(() -> {
                if (mOperation == op) finish(op, () -> mCb.onError(Error.TIMEOUT, 0));
            }, op, AUTH_TIMEOUT_MS);
            final boolean strict = mStore.isFeatureEnabled(Feature.REQUIRE_ATTENTION);
            mConnection.run(service -> call(() -> service.authenticate(face, strict,
                    new IAuthenticationCallback.Stub() {
                        @Override
                        public void onFrame(byte acquiredInfo, boolean recognized) {
                            mHandler.post(() -> onAuthenticationFrame(op, acquiredInfo,
                                    recognized));
                        }

                        @Override
                        public void onError(byte error) {
                            mHandler.post(() -> {
                                if (mOperation == op) finish(op, () -> mCb.onError(error, 0));
                            });
                        }
                    })));
        });
        return op;
    }

    private void onAuthenticationFrame(Operation op, byte acquiredInfo, boolean recognized) {
        if (mOperation != op) return;
        onFrame(op, acquiredInfo);
        if (acquiredInfo != AcquiredInfo.GOOD) return;
        if (recognized) {
            mHal.getLockout(mUserId).reset();
            // A WEAK sensor sends no token: keystore must not see one from us.
            finish(op, () -> mCb.onAuthenticationSucceeded(FaceStore.ENROLLMENT_ID, emptyToken()));
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (op.noMatchSince == 0) op.noMatchSince = now;
        if (++op.noMatchFrames >= NO_MATCH_FRAMES && now - op.noMatchSince >= NO_MATCH_MS) {
            final long lockedFor = mHal.getLockout(mUserId).addFailure();
            finish(op, () -> {
                if (mHal.getLockout(mUserId).isPermanent()) {
                    mCb.onLockoutPermanent();
                } else if (lockedFor > 0) {
                    mCb.onLockoutTimed(lockedFor);
                    mHandler.postDelayed(() -> call(mCb::onLockoutCleared), lockedFor);
                }
                mCb.onAuthenticationFailed();
            });
        }
    }

    private void onFrame(Operation op, byte acquiredInfo) {
        final AuthenticationFrame frame = new AuthenticationFrame();
        frame.data = new BaseFrame();
        frame.data.acquiredInfo = acquiredInfo;
        call(() -> mCb.onAuthenticationFrame(frame));
    }

    private ICancellationSignal unsupported() {
        mHandler.post(() -> call(() -> mCb.onError(Error.UNABLE_TO_PROCESS, 0)));
        return new Operation();
    }

    private void start(Operation op) {
        if (mOperation != null) {
            Slog.w(TAG, "Starting an operation while another one runs");
            finish(mOperation, () -> mCb.onError(Error.CANCELED, 0));
        }
        mOperation = op;
    }

    private void finish(Operation op, RemoteCall result) {
        mHandler.removeCallbacksAndMessages(op);
        if (mOperation == op) {
            mOperation = null;
            mConnection.stop();
        }
        call(result);
    }

    private int[] enrollments() {
        return mStore.hasFace() ? new int[] {FaceStore.ENROLLMENT_ID} : new int[0];
    }

    private static boolean isCredentialToken(HardwareAuthToken hat) {
        return hat != null && hat.mac != null && hat.mac.length > 0
                && (hat.authenticatorType & HardwareAuthenticatorType.PASSWORD) != 0;
    }

    private static HardwareAuthToken emptyToken() {
        final HardwareAuthToken hat = new HardwareAuthToken();
        hat.timestamp = new Timestamp();
        hat.mac = new byte[0];
        return hat;
    }

    private interface RemoteCall {
        void run() throws RemoteException;
    }

    private static void call(RemoteCall call) {
        try {
            call.run();
        } catch (RemoteException e) {
            Slog.e(TAG, "Callback failed", e);
        }
    }

    /** A running enrollment or authentication; the framework cancels it through this. */
    private final class Operation extends ICancellationSignal.Stub {
        long noMatchSince;
        int noMatchFrames;

        @Override
        public int getInterfaceVersion() {
            return this.VERSION;
        }

        @Override
        public String getInterfaceHash() {
            return this.HASH;
        }

        @Override
        public void cancel() {
            mHandler.post(() -> {
                if (mOperation == this) finish(this, () -> mCb.onError(Error.CANCELED, 0));
            });
        }
    }
}
