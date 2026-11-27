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
import android.content.om.IOverlayManager;
import android.hardware.biometrics.common.CommonProps;
import android.hardware.biometrics.common.ComponentInfo;
import android.hardware.biometrics.common.SensorStrength;
import android.hardware.biometrics.face.FaceSensorType;
import android.hardware.biometrics.face.IFace;
import android.hardware.biometrics.face.ISession;
import android.hardware.biometrics.face.ISessionCallback;
import android.hardware.biometrics.face.SensorProps;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Slog;
import android.util.SparseArray;

/**
 * LMODroid's software face HAL: an AIDL face HAL that runs inside system_server and leaves the
 * camera and the face model to the LMOFaceUnlock app. Registered as a WEAK sensor, so it only
 * unlocks the device and never authorizes keystore keys.
 */
public final class FaceHal extends IFace.Stub {
    private static final String TAG = "FaceUnlockHal";
    private static final String SETTINGS_OVERLAY = "com.libremobileos.faceunlock.settings.overlay";

    private static final int LOCKOUT_TIMED_THRESHOLD = 5;
    private static final int LOCKOUT_PERMANENT_THRESHOLD = 20;
    private static final long LOCKOUT_TIMED_DURATION_MS = 30_000;

    private final Context mContext;
    private final int mSensorId;
    private final Handler mHandler;
    private final SparseArray<Lockout> mLockouts = new SparseArray<>();

    public FaceHal(Context context, int sensorId) {
        mContext = context;
        mSensorId = sensorId;
        final HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
        mHandler.post(this::enableSettingsOverlay);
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
    public SensorProps[] getSensorProps() {
        final ComponentInfo component = new ComponentInfo();
        component.componentId = "lmodroid-faceunlock";
        component.hardwareVersion = "";
        component.firmwareVersion = "";
        component.serialNumber = "";
        component.softwareVersion = "";

        final SensorProps props = new SensorProps();
        props.commonProps = new CommonProps();
        props.commonProps.sensorId = mSensorId;
        props.commonProps.sensorStrength = SensorStrength.WEAK;
        props.commonProps.maxEnrollmentsPerUser = 1;
        props.commonProps.componentInfo = new ComponentInfo[] {component};
        props.sensorType = FaceSensorType.RGB;
        props.halControlsPreview = false;
        props.supportsDetectInteraction = false;
        return new SensorProps[] {props};
    }

    @Override
    public ISession createSession(int sensorId, int userId, ISessionCallback cb) {
        return new FaceSession(mContext, mHandler, this, userId, cb);
    }

    Lockout getLockout(int userId) {
        Lockout lockout = mLockouts.get(userId);
        if (lockout == null) {
            lockout = new Lockout();
            mLockouts.put(userId, lockout);
        }
        return lockout;
    }

    // Settings' enrollment and intro screens for our app; only wanted while this HAL is in use.
    private void enableSettingsOverlay() {
        final IOverlayManager overlayManager = IOverlayManager.Stub.asInterface(
                ServiceManager.getService(Context.OVERLAY_SERVICE));
        try {
            overlayManager.setEnabledExclusiveInCategory(SETTINGS_OVERLAY, UserHandle.USER_CURRENT);
        } catch (Exception e) {
            Slog.e(TAG, "Can't enable " + SETTINGS_OVERLAY, e);
        }
    }

    /** Failed attempts of one user: timed lockout after 5, permanent after 20 (until reset). */
    static final class Lockout {
        private int mFailed;
        private long mTimedUntil;

        boolean isPermanent() {
            return mFailed >= LOCKOUT_PERMANENT_THRESHOLD;
        }

        long timedRemainingMs() {
            return Math.max(0, mTimedUntil - SystemClock.elapsedRealtime());
        }

        /** Counts a failure; returns the new timed lockout's duration, or 0. */
        long addFailure() {
            mFailed++;
            if (!isPermanent() && mFailed % LOCKOUT_TIMED_THRESHOLD == 0) {
                mTimedUntil = SystemClock.elapsedRealtime() + LOCKOUT_TIMED_DURATION_MS;
                return LOCKOUT_TIMED_DURATION_MS;
            }
            return 0;
        }

        void reset() {
            mFailed = 0;
            mTimedUntil = 0;
        }
    }
}
