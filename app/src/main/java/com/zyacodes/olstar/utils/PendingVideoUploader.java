package com.zyacodes.olstar.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.cloudinary.android.MediaManager;
import com.cloudinary.android.callback.ErrorInfo;
import com.cloudinary.android.callback.UploadCallback;
import com.google.firebase.database.FirebaseDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps inspection videos that could not be uploaded (too large, bad connection)
 * safely on the device and uploads them later. When the upload succeeds, the video
 * is attached to the existing inspection record in Firebase.
 *
 * Usage:
 *  - VehicleInspectionActivity calls enqueue(...) after the photos were saved.
 *  - TripsActivity calls retryAll(...) in onResume().
 */
public final class PendingVideoUploader {

    private static final String TAG = "PendingVideoUploader";
    private static final String PREFS = "pending_inspection_videos";
    private static final String KEY_QUEUE = "queue";
    private static final String DB_URL = "https://olstar-5e642-default-rtdb.asia-southeast1.firebasedatabase.app/";

    /**
     * Largest video we try to upload. Cloudinary's free plan usually allows about 100 MB per video;
     * adjust this to your plan's limit. Videos above it stay on the device and are skipped.
     */
    public static final long MAX_VIDEO_BYTES = 90L * 1024 * 1024;

    private static boolean running;

    private PendingVideoUploader() {}

    /**
     * Moves the video out of the cache into app storage and remembers it for a later upload.
     * @param recordUrl full Firebase URL of the inspection record (DatabaseReference.toString())
     * @return true if the video is now safely queued
     */
    public static synchronized boolean enqueue(Context context, String videoPath, String recordUrl, long capturedAt) {
        if (videoPath == null || recordUrl == null) return false;
        File src = new File(videoPath);
        if (!src.isFile()) return false;

        File dir = new File(context.getFilesDir(), "pending-videos");
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        File dest = new File(dir, "PENDING_" + System.currentTimeMillis() + ".mp4");

        if (!src.renameTo(dest)) {
            try {
                copy(src, dest);
                src.delete();
            } catch (IOException e) {
                Log.e(TAG, "Could not store pending video", e);
                return false;
            }
        }

        try {
            JSONArray queue = readQueue(context);
            JSONObject item = new JSONObject();
            item.put("path", dest.getAbsolutePath());
            item.put("recordUrl", recordUrl);
            item.put("capturedAt", capturedAt);
            queue.put(item);
            writeQueue(context, queue);
            return true;
        } catch (JSONException e) {
            Log.e(TAG, "Could not queue pending video", e);
            return false;
        }
    }

    /** Tries to upload every held video, one at a time. Safe to call often. */
    public static void retryAll(Context context) {
        Context app = context.getApplicationContext();
        synchronized (PendingVideoUploader.class) {
            if (running) return;
            running = true;
        }
        processNext(app);
    }

    private static void processNext(final Context app) {
        final JSONObject item;
        synchronized (PendingVideoUploader.class) {
            item = nextUploadable(app);
            if (item == null) {
                running = false;
                return;
            }
        }

        final String path = item.optString("path");
        final File file = new File(path);

        try {
            MediaManager.get().upload(path).unsigned("OLStar").option("resource_type", "video")
                    .callback(new UploadCallback() {
                        @Override public void onSuccess(String requestId, Map resultData) {
                            Object url = resultData.get("secure_url");
                            if (!(url instanceof String) || !((String) url).startsWith("https://")) {
                                stop();
                                return;
                            }
                            Map<String, Object> video = new HashMap<>();
                            video.put("url", url);
                            video.put("publicId", String.valueOf(resultData.get("public_id")));
                            video.put("capturedAt", item.optLong("capturedAt"));

                            Map<String, Object> updates = new HashMap<>();
                            updates.put("video", video);
                            updates.put("videoStatus", "uploaded");

                            try {
                                FirebaseDatabase.getInstance(DB_URL)
                                        .getReferenceFromUrl(item.optString("recordUrl"))
                                        .updateChildren(updates)
                                        .addOnSuccessListener(unused -> {
                                            removeItem(app, path);
                                            file.delete();
                                            processNext(app);
                                        })
                                        .addOnFailureListener(e -> {
                                            Log.e(TAG, "Could not attach video to record", e);
                                            stop();
                                        });
                            } catch (RuntimeException e) {
                                Log.e(TAG, "Invalid record reference", e);
                                stop();
                            }
                        }

                        @Override public void onError(String requestId, ErrorInfo error) {
                            Log.e(TAG, "Pending video upload failed: code=" + error.getCode() + " desc=" + error.getDescription());
                            stop();
                        }

                        @Override public void onReschedule(String requestId, ErrorInfo error) {
                            Log.w(TAG, "Pending video upload interrupted: " + error.getDescription());
                            stop();
                        }

                        @Override public void onStart(String requestId) {}
                        @Override public void onProgress(String requestId, long bytes, long totalBytes) {}
                    }).dispatch();
        } catch (RuntimeException e) {
            // e.g. MediaManager not initialized yet; we will try again next time
            Log.w(TAG, "Could not start pending video upload", e);
            stop();
        }
    }

    private static void stop() {
        synchronized (PendingVideoUploader.class) {
            running = false;
        }
    }

    /** First queued video that exists and is small enough. Drops entries whose file is gone. */
    private static JSONObject nextUploadable(Context app) {
        JSONArray queue = readQueue(app);
        JSONArray keep = new JSONArray();
        JSONObject found = null;
        for (int i = 0; i < queue.length(); i++) {
            JSONObject entry = queue.optJSONObject(i);
            if (entry == null) continue;
            File f = new File(entry.optString("path"));
            if (!f.isFile()) continue; // file is gone, drop the entry
            keep.put(entry);
            if (found == null && f.length() <= MAX_VIDEO_BYTES) found = entry;
        }
        if (keep.length() != queue.length()) writeQueue(app, keep);
        return found;
    }

    private static synchronized void removeItem(Context app, String path) {
        JSONArray queue = readQueue(app);
        JSONArray keep = new JSONArray();
        for (int i = 0; i < queue.length(); i++) {
            JSONObject entry = queue.optJSONObject(i);
            if (entry != null && !path.equals(entry.optString("path"))) keep.put(entry);
        }
        writeQueue(app, keep);
    }

    private static JSONArray readQueue(Context app) {
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            return new JSONArray(prefs.getString(KEY_QUEUE, "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static void writeQueue(Context app, JSONArray queue) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_QUEUE, queue.toString()).apply();
    }

    private static void copy(File src, File dest) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
