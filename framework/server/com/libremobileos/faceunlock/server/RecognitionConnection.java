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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Slog;

import com.libremobileos.faceunlock.client.IFaceRecognitionService;

import java.util.function.Consumer;

/**
 * Binds the LMOFaceUnlock app's recognition service of one user while the HAL needs it, and a
 * while longer so a retry doesn't start the app and load the face model again.
 */
final class RecognitionConnection implements ServiceConnection {
    private static final String TAG = "FaceUnlockConnection";
    private static final ComponentName SERVICE = new ComponentName(
            "com.libremobileos.faceunlock", "com.libremobileos.faceunlock.FaceRecognitionService");
    private static final long UNBIND_DELAY_MS = 60_000;

    interface Listener {
        /** The app died or couldn't be started; the running operation is lost. */
        void onServiceLost();
    }

    private final Context mContext;
    private final Handler mHandler;
    private final int mUserId;
    private final Listener mListener;
    private final Runnable mUnbind = this::unbind;

    private boolean mBound;
    private IFaceRecognitionService mService;
    private Consumer<IFaceRecognitionService> mPending;

    RecognitionConnection(Context context, Handler handler, int userId, Listener listener) {
        mContext = context;
        mHandler = handler;
        mUserId = userId;
        mListener = listener;
    }

    /** Runs the action on the service once it's connected. Call on the handler's thread. */
    void run(Consumer<IFaceRecognitionService> action) {
        mHandler.removeCallbacks(mUnbind);
        if (mService != null) {
            action.accept(mService);
            return;
        }
        mPending = action;
        if (!mBound) {
            mBound = mContext.bindServiceAsUser(new Intent().setComponent(SERVICE), this,
                    Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE,
                    mHandler, UserHandle.of(mUserId));
            if (!mBound) {
                Slog.e(TAG, "Can't bind " + SERVICE + " for user " + mUserId);
                mContext.unbindService(this);
                mPending = null;
                mListener.onServiceLost();
            }
        }
    }

    /** Stops the running operation and unbinds later. Call on the handler's thread. */
    void stop() {
        mPending = null;
        if (mService != null) {
            try {
                mService.stop();
            } catch (RemoteException e) {
                Slog.w(TAG, "stop failed", e);
            }
        }
        mHandler.removeCallbacks(mUnbind);
        if (mBound) mHandler.postDelayed(mUnbind, UNBIND_DELAY_MS);
    }

    void unbind() {
        mHandler.removeCallbacks(mUnbind);
        mPending = null;
        mService = null;
        if (mBound) {
            mBound = false;
            mContext.unbindService(this);
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        mService = IFaceRecognitionService.Stub.asInterface(binder);
        final Consumer<IFaceRecognitionService> pending = mPending;
        mPending = null;
        if (pending != null) pending.accept(mService);
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Slog.w(TAG, "Recognition service died");
        mService = null;
        mPending = null;
        mListener.onServiceLost();
    }

    @Override
    public void onBindingDied(ComponentName name) {
        unbind();
        mListener.onServiceLost();
    }

    @Override
    public void onNullBinding(ComponentName name) {
        unbind();
        mListener.onServiceLost();
    }
}
