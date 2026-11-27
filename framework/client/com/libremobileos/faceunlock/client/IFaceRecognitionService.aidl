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

package com.libremobileos.faceunlock.client;

import com.libremobileos.faceunlock.client.IAuthenticationCallback;
import com.libremobileos.faceunlock.client.IEnrollmentCallback;

/** Bound by the face HAL in system_server; runs the camera and the face model. */
oneway interface IFaceRecognitionService {
    /** Looks for the enrolled faces (FaceDataEncoder format) until stop() is called. */
    void authenticate(String faces, boolean strict, IAuthenticationCallback callback);

    /** Hands the HAL's enrollment callback to the enrollment activity. */
    void enroll(IEnrollmentCallback callback);

    void stop();
}
