/*
 * Copyright (C) 2023 LibreMobileOS Foundation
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

import android.annotation.NonNull;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.TextUtils;
import android.util.Log;
import android.util.Size;
import android.view.OrientationEventListener;

import com.libremobileos.yifan.face.ImageUtils;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public class CameraService implements ImageReader.OnImageAvailableListener {

    private static final String TAG = "FaceUnlockCamera";
    private static final boolean DEBUG = FaceRecognitionService.DEBUG;

    /**
     * The camera preview size will be chosen to be the smallest frame by pixel size capable of
     * containing a DESIRED_SIZE x DESIRED_SIZE square.
     */
    private static final int MINIMUM_PREVIEW_SIZE = 320;

    private Handler mBackgroundHandler;
    private HandlerThread mBackgroundThread;
    private CameraDevice cameraDevice;
    private ImageReader previewReader;
    private byte[][] yuvBytes = null;
    private int[] rgbBytes = null;
    private boolean isProcessingFrame = false;
    private int yRowStride;
    private Runnable postInferenceCallback;
    private Runnable imageConverter;
    private Bitmap rgbFrameBitmap = null;
    private Size previewSize = null;
    private Size rotatedSize = null;
    private boolean cameraRequested = false;
    private int cameraGeneration = 0;
    private final Context mContext;
    private final CameraCallback mCallback;

    protected final Size desiredInputSize = new Size(640, 480);
    // The calculated actual processing width & height
    protected int imageOrientation;
    private int sensorOrientation = 0;

    private int currentOrientation = 0;
    private OrientationEventListener orientationListener;
    private static final int ORIENTATION_HYSTERESIS = 5;

    public interface CameraCallback {
        void setupFaceRecognizer(Size bitmapSize, int rotation);

        void processImage(Size previewSize, Size rotatedSize, Bitmap rgbBitmap, int rotation);

        void stop();

        void onCameraError();
    }

    public CameraService(Context context, CameraCallback callback) {
        mContext = context;
        mCallback = callback;
        setupOrientationListener();
    }

    private void setupOrientationListener() {
        orientationListener = new OrientationEventListener(mContext) {

            @Override
            public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int distance = Math.abs(orientation - currentOrientation);
                distance = Math.min(distance, 360 - distance);
                boolean changed = distance >= 45 + ORIENTATION_HYSTERESIS;
                if (changed) {
                    int newOrientation = ((orientation + 45) / 90 * 90 ) % 360;
                    switch(newOrientation) {
                        case 0:
                        case 90:
                        case 180:
                        case 270:
                            currentOrientation = newOrientation;
                            setupFaceRecognizer();
                            break;
                        default:
                            break;
                    }
                }
            }
        };
    }

    private void setupFaceRecognizer() {
        Size size = previewSize;
        Handler handler = mBackgroundHandler;
        if (size == null || handler == null) return;
        handler.post(
            () -> {
                imageOrientation = (sensorOrientation - currentOrientation + 360) % 360;
                if (imageOrientation % 180 != 0) {
                    rotatedSize = new Size(size.getHeight(), size.getWidth());
                } else {
                    rotatedSize = new Size(size.getWidth(), size.getHeight());
                }
                if (DEBUG) Log.d(TAG, "setting up face recognizer");
                mCallback.setupFaceRecognizer(rotatedSize, imageOrientation);
                if (DEBUG) Log.d(TAG, "done setting up face recognizer, opening camera");
            }
        );
    }

    // Callbacks of an earlier open (closed or replaced since) only close their camera.
    private CameraDevice.StateCallback newStateCallback(int generation) {
        return new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (DEBUG) Log.d(TAG, "onOpened");
                if (generation != cameraGeneration) {
                    camera.close();
                    return;
                }
                cameraDevice = camera;
                createCameraPreview();
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                if (DEBUG) Log.d(TAG, "onDisconnected");
                onCameraLost(camera, generation);
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                Log.w(TAG, "onError error=" + error);
                onCameraLost(camera, generation);
            }
        };
    }

    private void onCameraLost(CameraDevice camera, int generation) {
        camera.close();
        if (generation == cameraGeneration) onCameraFailed();
    }

    private void onCameraFailed() {
        closeCamera();
        mCallback.onCameraError();
    }

    public void startBackgroundThread() {
        if (DEBUG) Log.d(TAG, "startBackgroundThread");
        mBackgroundThread = new HandlerThread("Camera Background");
        mBackgroundThread.start();
        mBackgroundHandler = new Handler(mBackgroundThread.getLooper());
    }

    public void stopBackgroundThread() {
        if (DEBUG) Log.d(TAG, "stopBackgroundThread");
        closeCamera();

        mBackgroundThread.quitSafely();
        try {
            mBackgroundThread.join();
        } catch (InterruptedException e) {
            Log.w(TAG, "Interrupted while stopping", e);
        }
        mBackgroundThread = null;
        mBackgroundHandler = null;
    }

    private void createCameraPreview() {
        if (DEBUG) Log.d(TAG, "createCameraPreview");
        final int generation = cameraGeneration;
        try {
            if (previewSize == null) {
                Log.e(TAG, "previewSize == null, should not happen, possibly race condition?");
                onCameraFailed();
                return;
            }

            previewReader =
                    ImageReader.newInstance(
                            previewSize.getWidth(),
                            previewSize.getHeight(),
                            ImageFormat.YUV_420_888,
                            2);

            previewReader.setOnImageAvailableListener(this, mBackgroundHandler);
            final CaptureRequest.Builder captureRequestBuilder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            captureRequestBuilder.addTarget(previewReader.getSurface());

            cameraDevice.createCaptureSession(
                    Collections.singletonList(previewReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(
                                @NonNull CameraCaptureSession cameraCaptureSession) {
                            // The camera is already closed
                            if (generation != cameraGeneration) {
                                return;
                            }
                            // When the session is ready, we start displaying the preview.
                            try {
                                // Auto focus should be continuous for camera preview.
                                captureRequestBuilder.set(
                                        CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                // Flash is automatically enabled when necessary.
                                captureRequestBuilder.set(
                                        CaptureRequest.CONTROL_AE_MODE,
                                        CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);

                                // Finally, we start displaying the camera preview.
                                cameraCaptureSession.setRepeatingRequest(
                                        captureRequestBuilder.build(), null, mBackgroundHandler);
                            } catch (final CameraAccessException e) {
                                Log.e(TAG, "Exception!", e);
                            }
                        }

                        @Override
                        public void onConfigureFailed(
                                @NonNull CameraCaptureSession cameraCaptureSession) {
                            Log.e(TAG, "Can't configure the capture session");
                            if (generation == cameraGeneration) onCameraFailed();
                        }
                    },
                    mBackgroundHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "Can't start the preview", e);
            onCameraFailed();
        }
    }

    /** Compares two {@code Size}s based on their areas. */
    private static class CompareSizesByArea implements Comparator<Size> {
        @Override
        public int compare(final Size lhs, final Size rhs) {
            // We cast here to ensure the multiplications won't overflow
            return Long.signum(
                    (long) lhs.getWidth() * lhs.getHeight()
                            - (long) rhs.getWidth() * rhs.getHeight());
        }
    }

    /**
     * Given {@code choices} of {@code Size}s supported by a camera, chooses the smallest one whose
     * width and height are at least as large as the minimum of both, or an exact match if possible.
     *
     * @param choices The list of sizes that the camera supports for the intended output class
     * @param width The minimum desired width
     * @param height The minimum desired height
     * @return The optimal {@code Size}, or an arbitrary one if none were big enough
     */
    private static Size chooseOptimalSize(final Size[] choices, final int width, final int height) {
        final int minSize = Math.max(Math.min(width, height), MINIMUM_PREVIEW_SIZE);
        final Size desiredSize = new Size(width, height);

        // Collect the supported resolutions that are at least as big as the preview Surface
        boolean exactSizeFound = false;
        final List<Size> bigEnough = new ArrayList<>();
        final List<Size> tooSmall = new ArrayList<>();
        for (final Size option : choices) {
            if (option.equals(desiredSize)) {
                // Set the size but don't return yet so that remaining sizes will still be logged.
                exactSizeFound = true;
            }

            if (option.getHeight() >= minSize && option.getWidth() >= minSize) {
                bigEnough.add(option);
            } else {
                tooSmall.add(option);
            }
        }

        Log.i(TAG, "Desired size: " + desiredSize + ", min size: " + minSize + "x" + minSize);
        Log.i(TAG, "Valid preview sizes: [" + TextUtils.join(", ", bigEnough) + "]");
        Log.i(TAG, "Rejected preview sizes: [" + TextUtils.join(", ", tooSmall) + "]");

        if (exactSizeFound) {
            Log.i(TAG, "Exact size match found.");
            return desiredSize;
        }

        // Pick the smallest of those, assuming we found any
        if (bigEnough.size() > 0) {
            final Size chosenSize = Collections.min(bigEnough, new CompareSizesByArea());
            Log.i(TAG, "Chosen size: " + chosenSize.getWidth() + "x" + chosenSize.getHeight());
            return chosenSize;
        } else {
            Log.e(TAG, "Couldn't find any suitable preview size");
            return choices[0];
        }
    }

    public void openCamera() {
        if (DEBUG) Log.d(TAG, "openCamera");
        mBackgroundHandler.post(
                () -> {
                    if (cameraRequested) {
                        if (DEBUG) Log.d(TAG, "camera already open");
                        return;
                    }
                    cameraRequested = true;
                    final int generation = ++cameraGeneration;
                    orientationListener.enable();
                    CameraManager manager =
                            (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
                    try {
                        String cameraId = manager.getCameraIdList()[0];
                        for (String id : manager.getCameraIdList()) {
                            CameraCharacteristics characteristics =
                                    manager.getCameraCharacteristics(id);
                            if (characteristics.get(CameraCharacteristics.LENS_FACING)
                                    == CameraCharacteristics.LENS_FACING_FRONT) {
                                cameraId = id;
                                break;
                            }
                        }
                        CameraCharacteristics characteristics =
                                manager.getCameraCharacteristics(cameraId);
                        StreamConfigurationMap map =
                                characteristics.get(
                                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        sensorOrientation =
                                characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);

                        assert map != null;

                        // Danger, W.R.! Attempting to use too large a preview size could  exceed
                        // the camera
                        // bus' bandwidth limitation, resulting in gorgeous previews but the storage
                        // of
                        // garbage capture data.
                        previewSize =
                                chooseOptimalSize(
                                        map.getOutputSizes(SurfaceTexture.class),
                                        desiredInputSize.getWidth(),
                                        desiredInputSize.getHeight());
                        rotatedSize = previewSize;

                        rgbFrameBitmap =
                                Bitmap.createBitmap(
                                        previewSize.getWidth(),
                                        previewSize.getHeight(),
                                        Bitmap.Config.ARGB_8888);

                        setupFaceRecognizer();
                        manager.openCamera(cameraId, newStateCallback(generation), mBackgroundHandler);
                    } catch (CameraAccessException | SecurityException
                            | IllegalArgumentException | IndexOutOfBoundsException e) {
                        Log.e(TAG, "Can't open the camera", e);
                        onCameraFailed();
                    }
                });
    }

    /** Closes the camera on its thread, after the frame being processed. */
    public void stopCamera() {
        final Handler handler = mBackgroundHandler;
        if (handler != null) handler.post(this::closeCamera);
    }

    public void closeCamera() {
        if (DEBUG) Log.d(TAG, "closeCamera");
        cameraRequested = false;
        cameraGeneration++;
        previewSize = null;
        if (null != previewReader) {
            previewReader.close();
            previewReader = null;
        }
        if (null != cameraDevice) {
            cameraDevice.close();
            cameraDevice = null;
            mBackgroundHandler.post(() -> mCallback.stop());
        }
        // sets postInferenceCallback to null and frees reference to image
        readyForNextImage();
        rotatedSize = null;
        imageOrientation = 0;
        rgbFrameBitmap = null;
        imageConverter = null;
        rgbBytes = null;
        yuvBytes = null;
        currentOrientation = 0;
        orientationListener.disable();
    }

    private void fillBytes(final Image.Plane[] planes, final byte[][] yuvBytes) {
        // Because of the variable row stride it's not possible to know in
        // advance the actual necessary dimensions of the yuv planes.
        for (int i = 0; i < planes.length; ++i) {
            final ByteBuffer buffer = planes[i].getBuffer();
            if (yuvBytes[i] == null) {
                yuvBytes[i] = new byte[buffer.capacity()];
            }
            buffer.get(yuvBytes[i]);
        }
    }

    private int[] getRgbBytes() {
        imageConverter.run();
        return rgbBytes;
    }

    public void readyForNextImage() {
        if (postInferenceCallback != null) {
            postInferenceCallback.run();
            postInferenceCallback = null;
        }
    }

    @Override
    public void onImageAvailable(ImageReader reader) {
        // Trace.beginSection("imageAvailable");
        try {
            if (DEBUG) Log.d(TAG, "onImageAvailable");
            final Image image = reader.acquireLatestImage();

            if (image == null) {
                if (DEBUG) Log.d(TAG, "image is null");
                return;
            }

            if (previewSize == null) {
                // Camera is currently being destroyed.
                if (DEBUG) Log.d(TAG, "previewSize is null");
                image.close();
                return;
            }

            int previewWidth = previewSize.getWidth();
            int previewHeight = previewSize.getHeight();

            if (rgbBytes == null) {
                rgbBytes = new int[previewWidth * previewHeight];
            }
            if (yuvBytes == null) {
                yuvBytes = new byte[3][];
            }

            if (isProcessingFrame) {
                if (DEBUG) Log.d(TAG, "still processing image, skipping this one");
                image.close();
                return;
            }
            isProcessingFrame = true;
            if (DEBUG) Log.d(TAG, "start processing image " + image.hashCode());
            final Image.Plane[] planes = image.getPlanes();
            fillBytes(planes, yuvBytes);
            yRowStride = planes[0].getRowStride();
            final int uvRowStride = planes[1].getRowStride();
            final int uvPixelStride = planes[1].getPixelStride();

            imageConverter =
                    () ->
                            ImageUtils.convertYUV420ToARGB8888(
                                    yuvBytes[0],
                                    yuvBytes[1],
                                    yuvBytes[2],
                                    previewWidth,
                                    previewHeight,
                                    yRowStride,
                                    uvRowStride,
                                    uvPixelStride,
                                    rgbBytes);

            postInferenceCallback =
                    () -> {
                        if (DEBUG) Log.d(TAG, "done processing image " + image.hashCode());
                        image.close();
                        isProcessingFrame = false;
                    };

            rgbFrameBitmap.setPixels(
                    getRgbBytes(), 0, previewWidth, 0, 0, previewWidth, previewHeight);

            mCallback.processImage(previewSize, rotatedSize, rgbFrameBitmap, imageOrientation);
        } catch (final Exception e) {
            Log.e(TAG, "Exception!", e);
        } finally {
            // Trace.endSection();
        }
    }
}
