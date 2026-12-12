package com.zyacodes.olstar.drivers;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.media.MediaMetadataRetriever;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.bumptech.glide.Glide;
import com.cloudinary.android.MediaManager;
import com.cloudinary.android.callback.ErrorInfo;
import com.cloudinary.android.callback.UploadCallback;
import com.google.firebase.database.ServerValue;
import com.zyacodes.olstar.R;
import com.zyacodes.olstar.utils.PendingVideoUploader;
import com.zyacodes.olstar.utils.VehicleInspectionPolicy;
import com.zyacodes.olstar.utils.VehicleInspectionRepository;
import com.zyacodes.olstar.utils.VehicleInspectionRepository.Requirement;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

public class VehicleInspectionActivity extends AppCompatActivity {
    public static final String EXTRA_TRIP_ID = "tripId";

    // TODO: put your NEW Cloudinary cloud name here (must match TripsActivity.initCloudinary)
    private static final String CLOUD_NAME = "YOUR_NEW_CLOUD_NAME";

    private static final int MEDIA_COUNT = VehicleInspectionPolicy.MEDIA_COUNT;
    private static final int[] SLOT_IDS = {R.id.vehicleFrontSlot1, R.id.vehicleFrontSlot2,
            R.id.vehicleBackSlot1, R.id.vehicleBackSlot2, R.id.vehicleLeftSlot1,
            R.id.vehicleLeftSlot2, R.id.vehicleLeftSlot3, R.id.vehicleLeftSlot4,
            R.id.vehicleRightSlot1, R.id.vehicleRightSlot2, R.id.vehicleRightSlot3,
            R.id.vehicleRightSlot4, R.id.vehicleInsideSlot1, R.id.vehicleInsideSlot2,
            R.id.vehicleVideoSlot};
    private static final int[] SIDE_LABELS = {R.string.vehicle_photo_front, R.string.vehicle_photo_back,
            R.string.vehicle_photo_left, R.string.vehicle_photo_right, R.string.vehicle_photo_inside};

    private final String[] photoPaths = new String[MEDIA_COUNT];
    private final long[] capturedAt = new long[MEDIA_COUNT];
    private final String[] uploadedUrls = new String[MEDIA_COUNT];
    private final String[] publicIds = new String[MEDIA_COUNT];
    private final Button[] captureButtons = new Button[MEDIA_COUNT];
    private TextView details, status;
    private Button submit, retry;
    private ProgressBar progress;
    private Requirement requirement;
    private int pendingSide = -1;
    private String pendingPath;
    private boolean uploading;
    private int uploadAttempt;
    private long clockTime, clockElapsed;
    private String photoContext;
    // True when the video was too large or failed to upload and is being held for a later upload
    private boolean videoHeld;
    private final Handler deadlineHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshDeadline = () -> {
        if (isDestroyed() || isFinishing() || requirement == null) return;
        if (!uploading) showCaptureStatus();
        updateControls();
    };

    // TakePicture opens the camera into a newly created app-owned file. No gallery picker is used.
    private final ActivityResultLauncher<Uri> camera = registerForActivityResult(
            new ActivityResultContracts.TakePicture(), success -> onCameraResult(success));
    private final ActivityResultLauncher<Uri> videoCamera = registerForActivityResult(
            new ActivityResultContracts.CaptureVideo(), success -> onCameraResult(success));
    private final ActivityResultLauncher<String> permission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) openCamera();
                else showError("Camera permission is required to capture the inspection photos and video.", false);
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_vehicle_inspection);
        details = findViewById(R.id.vehicleInspectionDetails);
        status = findViewById(R.id.vehicleInspectionStatus);
        submit = findViewById(R.id.vehicleInspectionSubmit);
        retry = findViewById(R.id.vehicleInspectionRetry);
        progress = findViewById(R.id.vehicleInspectionProgress);
        progress.setMax(MEDIA_COUNT);
        submit.setText(getString(R.string.vehicle_photo_submit, VehicleInspectionPolicy.PHOTO_COUNT));
        // Discard older layouts so captures cannot be assigned to the wrong media slots.
        if (savedInstanceState != null && savedInstanceState.getInt("photoSlotCount") == MEDIA_COUNT) {
            restore(savedInstanceState.getStringArray("paths"), photoPaths);
            restore(savedInstanceState.getStringArray("urls"), uploadedUrls);
            restore(savedInstanceState.getStringArray("publicIds"), publicIds);
            long[] times = savedInstanceState.getLongArray("capturedAt");
            if (times != null) System.arraycopy(times, 0, capturedAt, 0, Math.min(times.length, MEDIA_COUNT));
            pendingSide = savedInstanceState.getInt("pendingSide", -1);
            pendingPath = savedInstanceState.getString("pendingPath");
            clockTime = savedInstanceState.getLong("clockTime");
            clockElapsed = savedInstanceState.getLong("clockElapsed");
            photoContext = savedInstanceState.getString("photoContext");
        }
        for (int side = 0; side < MEDIA_COUNT; side++) {
            final int index = side;
            View slot = findViewById(SLOT_IDS[side]);
            ((TextView) slot.findViewById(R.id.vehicleSideLabel)).setText(slotLabel(side));
            captureButtons[side] = slot.findViewById(R.id.vehicleSideCapture);
            captureButtons[side].setOnClickListener(view -> takePhoto(index));
            renderSlot(side);
        }
        submit.setOnClickListener(view -> beginSubmission());
        retry.setOnClickListener(view -> loadRequirement());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (uploading) Toast.makeText(VehicleInspectionActivity.this,
                        "Please wait for the inspection to finish saving.", Toast.LENGTH_SHORT).show();
                else finish();
            }
        });
        initCloudinary();
        loadRequirement();
    }

    private void initCloudinary() {
        try {
            Map<String, Object> config = new HashMap<>();
            config.put("cloud_name", CLOUD_NAME);
            MediaManager.init(getApplicationContext(), config);
        } catch (IllegalStateException ignored) {
            // The trips screen may already have initialized Cloudinary.
        }
    }

    private void loadRequirement() {
        requirement = null;
        updateControls();
        retry.setVisibility(View.GONE);
        status.setText(R.string.vehicle_photo_checking);
        VehicleInspectionRepository.check(this, getIntent().getStringExtra(EXTRA_TRIP_ID),
                new VehicleInspectionRepository.Callback() {
                    @Override public void onResult(Requirement result) {
                        if (isDestroyed() || isFinishing()) return;
                        String context = result.window.date + "/" + result.vehicleKey + "/"
                                + result.window.period + "/" + result.uid;
                        if (!context.equals(photoContext)) {
                            for (int side = 0; side < MEDIA_COUNT; side++) clearPhoto(side);
                            deleteCapturedFile(pendingPath);
                            pendingPath = null;
                            pendingSide = -1;
                        }
                        photoContext = context;
                        requirement = result;
                        clockTime = result.currentTimeMillis();
                        clockElapsed = SystemClock.elapsedRealtime();
                        if (!result.required || result.submitted) {
                            finishSuccessfully();
                            return;
                        }
                        details.setText(result.vehicle + " • " + result.plate + "\n" + result.window.displayLabel());
                        for (int side = 0; side < MEDIA_COUNT; side++) {
                            if (photoPaths[side] != null && (!result.window.contains(capturedAt[side])
                                    || !new File(photoPaths[side]).isFile())) clearPhoto(side);
                            renderSlot(side);
                        }
                        showCaptureStatus();
                        updateControls();
                        deadlineHandler.removeCallbacks(refreshDeadline);
                        deadlineHandler.postDelayed(refreshDeadline,
                                Math.max(0, result.window.endMillis - result.currentTimeMillis() + 1));
                    }

                    @Override public void onError(String message) {
                        if (!isDestroyed() && !isFinishing()) showError(message, true);
                    }
                });
    }

    private void takePhoto(int side) {
        if (requirement == null || uploading) return;
        String restriction = requirement.captureRestriction();
        if (restriction != null) {
            showError(restriction, true);
            return;
        }
        pendingSide = side;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        } else {
            permission.launch(Manifest.permission.CAMERA);
        }
    }

    private void openCamera() {
        if (pendingSide < 0 || pendingSide >= MEDIA_COUNT) return;
        if (requirement == null) {
            showError("Please check the photo window again before taking a photo.", true);
            return;
        }
        String restriction = requirement.captureRestriction();
        if (restriction != null) {
            showError(restriction, true);
            updateControls();
            return;
        }
        try {
            File directory = new File(getCacheDir(), "vehicle-inspections");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create camera file");
            String side = (pendingSide == VehicleInspectionPolicy.VIDEO_INDEX ? "general" : VehicleInspectionPolicy.SIDES[VehicleInspectionPolicy.sideIndex(pendingSide)]);
            String photoKey = (pendingSide == VehicleInspectionPolicy.VIDEO_INDEX ? "video" : VehicleInspectionPolicy.photoKey(pendingSide));
            File photo = File.createTempFile("CAR_" + side + "_" + photoKey + "_", (pendingSide == VehicleInspectionPolicy.VIDEO_INDEX ? ".mp4" : ".jpg"), directory);
            pendingPath = photo.getAbsolutePath();
            Uri output = FileProvider.getUriForFile(this, getPackageName() + ".provider", photo);
            if (pendingSide == VehicleInspectionPolicy.VIDEO_INDEX) videoCamera.launch(output);
            else camera.launch(output);
        } catch (IOException | RuntimeException error) {
            deleteCapturedFile(pendingPath);
            pendingPath = null;
            showError("Unable to open the camera. Please try again.", false);
        }
    }

    private void onCameraResult(boolean success) {
        if (pendingSide < 0 || pendingSide >= MEDIA_COUNT || pendingPath == null) return;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(pendingPath, bounds);
        long captureTime = clockTime + SystemClock.elapsedRealtime() - clockElapsed;
        boolean withinWindow = requirement == null || requirement.window.contains(captureTime);
        if (success && (pendingSide == VehicleInspectionPolicy.VIDEO_INDEX
                ? isValidVideo(pendingPath) : bounds.outWidth > 0 && bounds.outHeight > 0)
                && clockTime > 0 && withinWindow) {
            clearPhoto(pendingSide);
            photoPaths[pendingSide] = pendingPath;
            capturedAt[pendingSide] = captureTime;
            renderSlot(pendingSide);
            status.setText(getString(R.string.vehicle_photo_count, mediaCount(), MEDIA_COUNT));
        } else {
            deleteCapturedFile(pendingPath);
            String restriction = requirement == null ? null : requirement.captureRestriction();
            status.setText(restriction == null
                    ? "No valid photo or video was captured. Please use the camera again." : restriction);
        }
        pendingPath = null;
        pendingSide = -1;
        updateControls();
    }

    private void renderSlot(int side) {
        View slot = findViewById(SLOT_IDS[side]);
        ImageView preview = slot.findViewById(R.id.vehicleSidePreview);
        preview.setContentDescription(slotLabel(side));
        boolean taken = photoPaths[side] != null && new File(photoPaths[side]).isFile();
        preview.setVisibility(taken ? View.VISIBLE : View.GONE);
        slot.findViewById(R.id.vehicleSidePlaceholder).setVisibility(taken ? View.GONE : View.VISIBLE);
        if (taken) Glide.with(this).load(new File(photoPaths[side])).fitCenter().into(preview);
        else {
            Glide.with(this).clear(preview);
            preview.setImageDrawable(null);
        }
        if (side == VehicleInspectionPolicy.VIDEO_INDEX)
            ((TextView) slot.findViewById(R.id.vehicleSidePlaceholder)).setText(R.string.vehicle_video_take);
        captureButtons[side].setText(side == VehicleInspectionPolicy.VIDEO_INDEX
                ? (taken ? R.string.vehicle_video_retake : R.string.vehicle_video_take)
                : (taken ? R.string.vehicle_photo_retake : R.string.vehicle_photo_take));
        captureButtons[side].setContentDescription(captureButtons[side].getText() + ": " + slotLabel(side));
    }

    private boolean isValidVideo(String path) {
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(path);
            String duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return "yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                    && duration != null && Long.parseLong(duration) > 0;
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private String slotLabel(int index) {
        if (index == VehicleInspectionPolicy.VIDEO_INDEX) return getString(R.string.vehicle_video_label);
        int side = VehicleInspectionPolicy.sideIndex(index);
        return getString(R.string.vehicle_photo_slot_label, getString(SIDE_LABELS[side]),
                Integer.parseInt(VehicleInspectionPolicy.photoKey(index).substring(5)));
    }

    private int mediaCount() {
        int count = 0;
        for (String path : photoPaths) if (path != null && new File(path).isFile()) count++;
        return count;
    }

    private void updateControls() {
        boolean enabled = requirement != null && !uploading && requirement.captureRestriction() == null;
        for (Button capture : captureButtons) if (capture != null) capture.setEnabled(enabled);
        submit.setEnabled(!uploading && hasAllOnTimeMedia());
        retry.setEnabled(!uploading);
    }

    private boolean hasAllOnTimeMedia() {
        return requirement != null && mediaCount() == MEDIA_COUNT
                && VehicleInspectionPolicy.areMediaOnTime(requirement.window, capturedAt,
                requirement.currentTimeMillis());
    }

    private void showCaptureStatus() {
        String restriction = requirement == null ? null : requirement.captureRestriction();
        if (restriction != null && hasAllOnTimeMedia()) {
            status.setText(R.string.vehicle_photo_ready_after_deadline);
        } else {
            status.setText(restriction == null
                    ? getString(R.string.vehicle_photo_count, mediaCount(), MEDIA_COUNT) : restriction);
        }
    }

    private void beginSubmission() {
        if (uploading || !hasAllOnTimeMedia()) return;
        uploading = true;
        videoHeld = false;
        uploadAttempt++;
        updateControls();
        retry.setVisibility(View.GONE);
        status.setText(R.string.vehicle_photo_checking);
        VehicleInspectionRepository.check(this, requirement.tripId, new VehicleInspectionRepository.Callback() {
            @Override public void onResult(Requirement latest) {
                if (isDestroyed() || isFinishing()) return;
                if (!latest.required || latest.submitted) {
                    finishSuccessfully();
                    return;
                }
                if (!latest.vehicleKey.equals(requirement.vehicleKey) || !latest.window.sameAs(requirement.window)) {
                    failSubmission("Your car or schedule has changed. Check again and retake the photos.");
                    requirement = null;
                    for (int side = 0; side < MEDIA_COUNT; side++) { clearPhoto(side); renderSlot(side); }
                    updateControls();
                    return;
                }
                requirement = latest;
                if (!VehicleInspectionPolicy.areMediaOnTime(latest.window, capturedAt, latest.currentTimeMillis())) {
                    failSubmission("All photos and the video must be captured within the allowed window. Please check again.");
                    return;
                }
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(0);
                uploadSide(0, uploadAttempt);
            }

            @Override public void onError(String message) { failSubmission(message); }
        });
    }

    /** True if the captured video is larger than what we can upload. */
    private boolean videoTooLarge() {
        String path = photoPaths[VehicleInspectionPolicy.VIDEO_INDEX];
        return path != null && new File(path).length() > PendingVideoUploader.MAX_VIDEO_BYTES;
    }

    /**
     * The video can't be uploaded right now (too large or the upload failed).
     * Keep it, carry on with the remaining uploads, and save the photos without it.
     */
    private void holdVideo(int side, int attempt) {
        videoHeld = true;
        progress.setProgress(side + 1);
        status.setText("The video is too large or could not be uploaded now. Saving the photos first...");
        uploadSide(side + 1, attempt);
    }

    private void uploadSide(int side, int attempt) {
        if (isDestroyed() || isFinishing() || attempt != uploadAttempt) return;
        if (side == MEDIA_COUNT) { saveInspection(); return; }
        if (uploadedUrls[side] != null) {
            progress.setProgress(side + 1);
            uploadSide(side + 1, attempt);
            return;
        }
        final boolean isVideo = side == VehicleInspectionPolicy.VIDEO_INDEX;
        if (isVideo && videoTooLarge()) {
            holdVideo(side, attempt);
            return;
        }
        status.setText(getString(R.string.vehicle_photo_uploading, side + 1, MEDIA_COUNT));
        try {
            MediaManager.get().upload(photoPaths[side]).unsigned("OLStar").option("resource_type",
                    isVideo ? "video" : "image").callback(new UploadCallback() {
                @Override public void onSuccess(String requestId, Map resultData) {
                    runOnUiThread(() -> {
                        if (isDestroyed() || isFinishing() || attempt != uploadAttempt) return;
                        Object url = resultData.get("secure_url");
                        if (!(url instanceof String) || !((String) url).startsWith("https://")) {
                            if (isVideo) holdVideo(side, attempt);
                            else failSubmission("The inspection upload did not return a valid URL. Please retry.");
                            return;
                        }
                        uploadedUrls[side] = (String) url;
                        publicIds[side] = String.valueOf(resultData.get("public_id"));
                        progress.setProgress(side + 1);
                        uploadSide(side + 1, attempt);
                    });
                }

                @Override public void onError(String requestId, ErrorInfo error) {
                    android.util.Log.e("CloudinaryUpload", "slot=" + side + " code=" + error.getCode()
                            + " desc=" + error.getDescription());
                    runOnUiThread(() -> {
                        if (attempt != uploadAttempt) return;
                        if (isVideo) holdVideo(side, attempt);
                        else failSubmission("Inspection upload failed: " + error.getDescription()
                                + ". Your captures are kept here; retry submitting.");
                    });
                }

                @Override public void onReschedule(String requestId, ErrorInfo error) {
                    runOnUiThread(() -> {
                        if (attempt != uploadAttempt) return;
                        if (isVideo) holdVideo(side, attempt);
                        else failSubmission("The upload was interrupted. Reconnect and retry submitting.");
                    });
                }

                @Override public void onStart(String requestId) {}
                @Override public void onProgress(String requestId, long bytes, long totalBytes) {}
            }).dispatch();
        } catch (RuntimeException error) {
            if (isVideo) holdVideo(side, attempt);
            else failSubmission("Unable to upload the inspection media. Please try again.");
        }
    }

    private void saveInspection() {
        status.setText(R.string.vehicle_photo_saving);
        VehicleInspectionRepository.check(this, requirement.tripId, new VehicleInspectionRepository.Callback() {
            @Override public void onResult(Requirement latest) {
                if (isDestroyed() || isFinishing()) return;
                if (!latest.required || latest.submitted) {
                    finishSuccessfully();
                    return;
                }
                if (!latest.uid.equals(requirement.uid) || !latest.vehicleKey.equals(requirement.vehicleKey)
                        || !latest.window.sameAs(requirement.window)) {
                    failSubmission("Your car or schedule has changed. Check again and take fresh photos.");
                    requirement = null;
                    updateControls();
                    return;
                }
                requirement = latest;
                writeInspectionRecord();
            }

            @Override public void onError(String message) { failSubmission(message); }
        });
    }

    private void writeInspectionRecord() {
        if (!VehicleInspectionPolicy.areMediaOnTime(requirement.window, capturedAt, requirement.currentTimeMillis())) {
            failSubmission("All photos and the video must be captured within the allowed window. Please contact dispatch.");
            return;
        }
        status.setText(R.string.vehicle_photo_saving);
        Map<String, Object> photos = new HashMap<>();
        for (int index = 0; index < VehicleInspectionPolicy.PHOTO_COUNT; index++) {
            String side = VehicleInspectionPolicy.SIDES[VehicleInspectionPolicy.sideIndex(index)];
            Map<String, Object> sidePhotos = (Map<String, Object>) photos.get(side);
            if (sidePhotos == null) {
                sidePhotos = new HashMap<>();
                photos.put(side, sidePhotos);
            }
            sidePhotos.put(VehicleInspectionPolicy.photoKey(index), mediaRecord(index));
        }
        Map<String, Object> record = new HashMap<>();
        record.put("driverId", requirement.uid);
        record.put("driverName", requirement.driverName);
        record.put("driverPhone", requirement.phone);
        record.put("plateNumber", requirement.plate);
        record.put("vehicleKey", requirement.vehicleKey);
        record.put("transportUnit", requirement.vehicle);
        record.put("tripId", requirement.tripId);
        record.put("date", requirement.window.date);
        record.put("period", requirement.window.period);
        record.put("windowStart", requirement.window.startMillis);
        record.put("windowEnd", requirement.window.endMillis);
        record.put("source", "camera");
        record.put("photos", photos);
        if (videoHeld) {
            // No "video" node yet; PendingVideoUploader adds it once the upload succeeds
            record.put("videoStatus", "pending");
        } else {
            record.put("video", mediaRecord(VehicleInspectionPolicy.VIDEO_INDEX));
            record.put("videoStatus", "uploaded");
        }
        record.put("submittedAt", ServerValue.TIMESTAMP);
        record.put("status", "complete");
        if (requirement.driverName.isEmpty()) {
            requirement.reference.getRoot().child("users").child(requirement.uid).get()
                    .addOnSuccessListener(profile -> {
                        if (isDestroyed() || isFinishing()) return;
                        String firstName = profile.child("firstName").getValue(String.class);
                        String lastName = profile.child("lastName").getValue(String.class);
                        String name = ((firstName == null ? "" : firstName.trim()) + " "
                                + (lastName == null ? "" : lastName.trim())).trim();
                        if (name.isEmpty()) {
                            failSubmission("Your driver name is missing. Please contact dispatch before submitting.");
                            return;
                        }
                        record.put("driverName", name);
                        persistInspectionRecord(record);
                    })
                    .addOnFailureListener(error -> failSubmission("Unable to load your driver name. Please retry submitting."));
        } else {
            persistInspectionRecord(record);
        }
    }

    private Map<String, Object> mediaRecord(int index) {
        Map<String, Object> media = new HashMap<>();
        media.put("url", uploadedUrls[index]);
        media.put("publicId", publicIds[index]);
        media.put("capturedAt", capturedAt[index]);
        return media;
    }

    private void persistInspectionRecord(Map<String, Object> record) {
        // One write: a partial photo upload never satisfies the trip requirement.
        requirement.reference.setValue(record)
                .addOnSuccessListener(unused -> {
                    boolean videoPending = videoHeld;
                    if (videoPending) {
                        // Move the video to app storage so it survives this screen closing;
                        // it is uploaded later and attached to this record.
                        boolean queued = PendingVideoUploader.enqueue(getApplicationContext(),
                                photoPaths[VehicleInspectionPolicy.VIDEO_INDEX],
                                requirement.reference.toString(),
                                capturedAt[VehicleInspectionPolicy.VIDEO_INDEX]);
                        if (queued) photoPaths[VehicleInspectionPolicy.VIDEO_INDEX] = null;
                    }
                    finishSuccessfully(videoPending);
                })
                .addOnFailureListener(error -> failSubmission("Unable to save the inspection record. Please retry submitting."));
    }

    private void finishSuccessfully() {
        finishSuccessfully(false);
    }

    private void finishSuccessfully(boolean videoPending) {
        if (isDestroyed() || isFinishing()) return;
        uploading = false;
        if (videoPending) {
            Toast.makeText(this, "Inspection photos saved. The video will upload later when it can.",
                    Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, R.string.vehicle_photo_complete, Toast.LENGTH_LONG).show();
        }
        setResult(RESULT_OK);
        finish();
    }

    private void failSubmission(String message) {
        if (isDestroyed() || isFinishing()) return;
        uploading = false;
        uploadAttempt++;
        progress.setVisibility(View.GONE);
        showError(message, true);
        updateControls();
    }

    private void showError(String message, boolean allowRetry) {
        status.setText(message);
        retry.setVisibility(allowRetry ? View.VISIBLE : View.GONE);
    }

    private void clearPhoto(int side) {
        deleteCapturedFile(photoPaths[side]);
        photoPaths[side] = null;
        capturedAt[side] = 0;
        uploadedUrls[side] = null;
        publicIds[side] = null;
    }

    private void deleteCapturedFile(String path) {
        if (path == null) return;
        try {
            File photo = new File(path);
            File directory = new File(getCacheDir(), "vehicle-inspections");
            if (photo.getCanonicalPath().startsWith(directory.getCanonicalPath() + File.separator)) photo.delete();
        } catch (IOException ignored) {}
    }

    private void restore(String[] source, String[] target) {
        if (source != null) System.arraycopy(source, 0, target, 0, Math.min(source.length, target.length));
    }

    @Override protected void onSaveInstanceState(@NonNull Bundle state) {
        state.putInt("photoSlotCount", MEDIA_COUNT);
        state.putStringArray("paths", photoPaths);
        state.putStringArray("urls", uploadedUrls);
        state.putStringArray("publicIds", publicIds);
        state.putLongArray("capturedAt", capturedAt);
        state.putInt("pendingSide", pendingSide);
        state.putString("pendingPath", pendingPath);
        state.putLong("clockTime", clockTime);
        state.putLong("clockElapsed", clockElapsed);
        state.putString("photoContext", photoContext);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        deadlineHandler.removeCallbacks(refreshDeadline);
        if (isFinishing()) {
            for (String path : photoPaths) deleteCapturedFile(path);
            deleteCapturedFile(pendingPath);
        }
        super.onDestroy();
    }
}