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

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.hardware.biometrics.face.AcquiredInfo;
import android.hardware.biometrics.face.Error;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;
import android.util.Size;

import com.libremobileos.faceunlock.client.IAuthenticationCallback;
import com.libremobileos.faceunlock.client.IEnrollmentCallback;
import com.libremobileos.faceunlock.client.IFaceRecognitionService;
import com.libremobileos.yifan.face.FaceDataEncoder;
import com.libremobileos.yifan.face.FaceRecognizer;
import com.libremobileos.yifan.face.VolatileFaceStorageBackend;

import java.util.List;
import java.util.function.Consumer;

/**
 * Camera and face model for LMODroid's face HAL in system_server, which binds this service while
 * it authenticates or enrolls. The model stays loaded while the process lives.
 */
public class FaceRecognitionService extends Service implements CameraService.CameraCallback {
    private static final String TAG = "FaceUnlockRecognition";
    static final boolean DEBUG = Log.isLoggable("FaceUnlock", Log.DEBUG);

    private static final String FACE = "Face";

    private static final Object sEnrollmentLock = new Object();
    private static IEnrollmentCallback sEnrollmentCallback;
    private static Consumer<IEnrollmentCallback> sEnrollmentListener;

    private final VolatileFaceStorageBackend mFaces = new VolatileFaceStorageBackend();

    private CameraService mCamera;
    private HandlerThread mModelThread;
    private Handler mModelHandler;
    private volatile IAuthenticationCallback mCallback;
    private volatile boolean mStrict;
    private volatile FaceRecognizer mRecognizer;
    private volatile boolean mRecognizerStrict;

    /** The enrollment activity gets the HAL's callback through this, now or once it comes. */
    static void setEnrollmentListener(Consumer<IEnrollmentCallback> listener) {
        synchronized (sEnrollmentLock) {
            sEnrollmentListener = listener;
            if (listener != null && sEnrollmentCallback != null) {
                listener.accept(sEnrollmentCallback);
            }
        }
    }

    private static void setEnrollmentCallback(IEnrollmentCallback callback) {
        synchronized (sEnrollmentLock) {
            sEnrollmentCallback = callback;
            if (callback != null && sEnrollmentListener != null) {
                sEnrollmentListener.accept(callback);
            }
        }
    }

    private final IBinder mBinder = new IFaceRecognitionService.Stub() {
        @Override
        public void authenticate(String faces, boolean strict, IAuthenticationCallback callback) {
            final float[][] face;
            try {
                face = FaceDataEncoder.decode(faces);
            } catch (IllegalArgumentException e) {
                Log.e(TAG, "Can't read the enrolled face", e);
                onError(callback, Error.UNABLE_TO_PROCESS);
                return;
            }
            mFaces.register(FACE, face, true);
            mStrict = strict;
            mCallback = callback;
            mCamera.openCamera();
        }

        @Override
        public void enroll(IEnrollmentCallback callback) {
            setEnrollmentCallback(callback);
        }

        @Override
        public void stop() {
            mCallback = null;
            setEnrollmentCallback(null);
            mCamera.stopCamera();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mModelThread = new HandlerThread("FaceUnlockModel");
        mModelThread.start();
        mModelHandler = new Handler(mModelThread.getLooper());
        mCamera = new CameraService(this, this);
        mCamera.startBackgroundThread();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public void onDestroy() {
        mCallback = null;
        setEnrollmentCallback(null);
        mCamera.stopBackgroundThread();
        mModelThread.quitSafely();
        super.onDestroy();
    }

    @Override
    public void setupFaceRecognizer(Size bitmapSize, int rotation) {
        final boolean strict = mStrict;
        final FaceRecognizer recognizer = mRecognizer;
        if (recognizer != null && strict == mRecognizerStrict) {
            // On the camera thread, between frames.
            recognizer.setInput(bitmapSize.getWidth(), bitmapSize.getHeight(), rotation);
            return;
        }
        // Frames must not be matched with the other mode's thresholds meanwhile.
        if (recognizer != null) mRecognizer = null;
        mModelHandler.post(() -> {
            if (mRecognizer != null && strict == mRecognizerStrict) {
                mRecognizer.setInput(bitmapSize.getWidth(), bitmapSize.getHeight(), rotation);
                return;
            }
            mRecognizer = null;
            mRecognizerStrict = strict;
            if (DEBUG) Log.d(TAG, "Loading the face model, strict=" + strict);
            mRecognizer = FaceRecognizer.create(
                    this,
                    mFaces,
                    0.6f, /* minimum confidence to consider object as face */
                    bitmapSize.getWidth(),
                    bitmapSize.getHeight(),
                    rotation,
                    strict ? 0.5f : 0.7f, /* maximum distance to the enrolled face */
                    strict ? 1 : 2, /* minimum count of matching models */
                    false,
                    false,
                    4);
        });
    }

    @Override
    public void processImage(Size previewSize, Size rotatedSize, Bitmap rgbBitmap, int rotation) {
        final IAuthenticationCallback callback = mCallback;
        final FaceRecognizer recognizer = mRecognizer;
        if (callback == null || recognizer == null) {
            mCamera.readyForNextImage();
            return;
        }
        final List<FaceRecognizer.Face> faces = recognizer.recognize(rgbBitmap);
        byte info = AcquiredInfo.GOOD;
        boolean recognized = false;
        if (faces.isEmpty()) {
            info = AcquiredInfo.NOT_DETECTED;
        } else if (faces.size() > 1) {
            // AcquiredInfo has nothing for "more than one face".
            info = AcquiredInfo.UNKNOWN;
        } else if (faces.get(0).getBrightnessHint() < 0) {
            info = AcquiredInfo.INSUFFICIENT;
        } else {
            recognized = faces.get(0).isRecognized();
        }
        if (DEBUG) Log.d(TAG, "frame: " + info + " recognized=" + recognized);
        try {
            callback.onFrame(info, recognized);
        } catch (RemoteException e) {
            Log.e(TAG, "onFrame failed", e);
        }
        if (recognized && mCallback == callback) {
            mCallback = null;
            mCamera.stopCamera();
        }
        mCamera.readyForNextImage();
    }

    @Override
    public void stop() {}

    @Override
    public void onCameraError() {
        final IAuthenticationCallback callback = mCallback;
        mCallback = null;
        // Not HW_UNAVAILABLE: the framework takes that as a dead HAL and drops the session.
        if (callback != null) onError(callback, Error.UNABLE_TO_PROCESS);
    }

    private static void onError(IAuthenticationCallback callback, byte error) {
        try {
            callback.onError(error);
        } catch (RemoteException e) {
            Log.e(TAG, "onError failed", e);
        }
    }
}
