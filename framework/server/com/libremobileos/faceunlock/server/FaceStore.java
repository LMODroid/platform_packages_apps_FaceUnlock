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

import android.hardware.biometrics.face.Feature;
import android.os.Environment;
import android.util.AtomicFile;
import android.util.Slog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** The enrolled face and its settings of one user, in /data/vendor_de/<user>/facedata. */
final class FaceStore {
    private static final String TAG = "FaceUnlockStore";

    /** The one enrollment a user can have; the HIDL HAL used the same id. */
    static final int ENROLLMENT_ID = 100;

    // Same layout as the HIDL HAL's, so its enrollments keep working:
    // faces/<base64url("Face")> holds the face model, settings the HIDL feature bits.
    private static final String FACE_FILE = "faces/RmFjZQ==";
    private static final String FEATURES_FILE = "settings";
    private static final String AUTHENTICATOR_ID_FILE = "authenticator_id";
    private static final String OLD_TOKEN_FILE = ".FACE_HAT";
    private static final int ATTENTION_BIT = 1 << 1;
    private static final int DIVERSE_POSES_BIT = 1 << 2;
    private static final int DEFAULT_FEATURES = ATTENTION_BIT | DIVERSE_POSES_BIT;

    private static final SecureRandom sRandom = new SecureRandom();

    private final File mDir;

    FaceStore(int userId) {
        mDir = new File(Environment.getDataVendorDeDirectory(userId), "facedata");
        new File(mDir, OLD_TOKEN_FILE).delete();
    }

    boolean hasFace() {
        return new File(mDir, FACE_FILE).exists();
    }

    String readFace() {
        try {
            return new String(new AtomicFile(new File(mDir, FACE_FILE)).readFully(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    boolean writeFace(String face) {
        new File(mDir, FACE_FILE).getParentFile().mkdirs();
        return write(FACE_FILE, face);
    }

    void delete() {
        for (String name : new String[] {FACE_FILE, FEATURES_FILE, AUTHENTICATOR_ID_FILE}) {
            new AtomicFile(new File(mDir, name)).delete();
        }
    }

    boolean isFeatureEnabled(byte feature) {
        return (readInt(FEATURES_FILE, DEFAULT_FEATURES) & bit(feature)) != 0;
    }

    boolean setFeatures(byte[] features, byte... alwaysEnabled) {
        int bits = 0;
        for (byte feature : features) bits |= bit(feature);
        for (byte feature : alwaysEnabled) bits |= bit(feature);
        return write(FEATURES_FILE, String.valueOf(bits));
    }

    boolean setFeature(byte feature, boolean enabled) {
        final int bits = readInt(FEATURES_FILE, DEFAULT_FEATURES);
        return write(FEATURES_FILE,
                String.valueOf(enabled ? bits | bit(feature) : bits & ~bit(feature)));
    }

    long getAuthenticatorId() {
        if (!hasFace()) return 0;
        final long id = readLong(AUTHENTICATOR_ID_FILE, 0);
        return id != 0 ? id : newAuthenticatorId();
    }

    long newAuthenticatorId() {
        long id;
        do {
            id = sRandom.nextLong();
        } while (id == 0);
        write(AUTHENTICATOR_ID_FILE, String.valueOf(id));
        return id;
    }

    private static int bit(byte feature) {
        switch (feature) {
            case Feature.REQUIRE_ATTENTION:
                return ATTENTION_BIT;
            case Feature.REQUIRE_DIVERSE_POSES:
                return DIVERSE_POSES_BIT;
            default:
                return 0;
        }
    }

    private int readInt(String name, int fallback) {
        return (int) readLong(name, fallback);
    }

    private long readLong(String name, long fallback) {
        try {
            return Long.parseLong(new String(new AtomicFile(new File(mDir, name)).readFully(),
                    StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            return fallback;
        }
    }

    private boolean write(String name, String data) {
        final AtomicFile file = new AtomicFile(new File(mDir, name));
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            out.write(data.getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
            return true;
        } catch (IOException e) {
            Slog.e(TAG, "Can't write " + name, e);
            file.failWrite(out);
            return false;
        }
    }
}
