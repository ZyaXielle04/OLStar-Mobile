package com.zyacodes.olstar.utils;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;

import java.util.concurrent.atomic.AtomicInteger;

/** Reads the current assignment and saved inspection before allowing a trip action. */
public final class VehicleInspectionRepository {
    private static final String TAG = "VehicleInspection";
    private static final AtomicInteger NEXT_CHECK_ID = new AtomicInteger();
    private static final String DATABASE_URL =
            "https://olstar-5e642-default-rtdb.asia-southeast1.firebasedatabase.app/";

    public interface Callback {
        void onResult(Requirement requirement);
        void onError(String message);
    }

    private VehicleInspectionRepository() {}

    public static void check(Context context, String tripId, Callback resultCallback) {
        Diagnostics diagnostics = new Diagnostics(context, tripId);
        Callback callback = new Callback() {
            @Override public void onResult(Requirement requirement) {
                diagnostics.debug("Check finished: required=" + requirement.required
                        + "; submitted=" + requirement.submitted);
                resultCallback.onResult(requirement);
            }

            @Override public void onError(String message) {
                diagnostics.warning("Check blocked: " + message, null);
                resultCallback.onError(message);
            }
        };
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        String phone = context.getSharedPreferences("login", Context.MODE_PRIVATE)
                .getString("phone", null);
        diagnostics.debug("Check started: screen=" + context.getClass().getSimpleName()
                + "; authUid=" + (user == null ? "none" : user.getUid())
                + "; anonymous=" + (user != null && user.isAnonymous())
                + "; phoneSessionPresent=" + (phone != null));
        if (user == null || phone == null || tripId == null || tripId.isEmpty()) {
            callback.onError("Your session has expired. Please sign in again.");
            return;
        }
        FirebaseDatabase database = FirebaseDatabase.getInstance(DATABASE_URL);
        diagnostics.debug("Firebase target: projectId=" + database.getApp().getOptions().getProjectId()
                + "; database=" + DATABASE_URL);
        whenConnected(database, () -> {
                diagnostics.debug("Reading server time offset");
                database.getReference(".info/serverTimeOffset")
                        .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot offsetSnapshot) {
                        Long offset = offsetSnapshot.getValue(Long.class);
                        diagnostics.debug("Server time received: offsetMillis=" + offset);
                        long now = System.currentTimeMillis() + (offset == null ? 0 : offset);
                        long elapsed = SystemClock.elapsedRealtime();
                        diagnostics.debug("Reading schedules for assignment and photo-window checks");
                        database.getReference("schedules").get()
                                .addOnSuccessListener(schedules -> readRequirement(database, schedules,
                                        tripId, user.getUid(), phone, now, elapsed, callback, diagnostics))
                                .addOnFailureListener(error -> {
                                    diagnostics.warning("Schedules read failed", error);
                                    callback.onError("Unable to check your trip. Please try again.");
                                });
                    }

                    @Override public void onCancelled(@NonNull DatabaseError error) {
                        diagnostics.databaseError("Server time read", error);
                        callback.onError("Unable to check the current time. Please try again.");
                    }
                });
        }, callback, diagnostics);
    }

    private static void whenConnected(FirebaseDatabase database, Runnable action, Callback callback,
                                      Diagnostics diagnostics) {
        diagnostics.debug("Waiting for Firebase connection (timeoutMillis=10000)");
        DatabaseReference connected = database.getReference(".info/connected");
        Handler handler = new Handler(Looper.getMainLooper());
        class ConnectionListener implements ValueEventListener {
            private boolean done;
            private final Runnable timeout = () -> {
                if (done) return;
                close();
                diagnostics.warning("Firebase connection timed out", null);
                callback.onError("Connect to the internet to check the car photos.");
            };

            void close() {
                done = true;
                handler.removeCallbacks(timeout);
                connected.removeEventListener(this);
            }

            @Override public void onDataChange(@NonNull DataSnapshot snapshot) {
                diagnostics.debug("Firebase connection: connected=" + snapshot.getValue(Boolean.class));
                if (!done && Boolean.TRUE.equals(snapshot.getValue(Boolean.class))) {
                    close();
                    action.run();
                }
            }

            @Override public void onCancelled(@NonNull DatabaseError error) {
                if (done) return;
                close();
                diagnostics.databaseError("Firebase connection listener", error);
                callback.onError("Unable to connect. Please try again.");
            }
        }
        ConnectionListener listener = new ConnectionListener();
        handler.postDelayed(listener.timeout, 10_000);
        connected.addValueEventListener(listener);
    }

    private static void readRequirement(FirebaseDatabase database, DataSnapshot schedules,
                                        String tripId, String uid, String phone, long now,
                                        long elapsed, Callback callback, Diagnostics diagnostics) {
        DataSnapshot trip = schedules.child(tripId);
        diagnostics.debug("Schedule loaded: exists=" + trip.exists()
                + "; assignmentMatchesSession=" + phone.equals(string(trip, "current/cellPhone"))
                + "; status=" + string(trip, "status"));
        if (!phone.equals(string(trip, "current/cellPhone"))) {
            callback.onError("This trip is no longer assigned to you. Refresh your trips.");
            return;
        }
        String status = string(trip, "status");
        if (VehicleInspectionPolicy.isExcluded(status) || "Completed".equalsIgnoreCase(status)) {
            callback.onError("This trip is already closed. Refresh your trips.");
            return;
        }
        VehicleInspectionPolicy.Window window;
        try {
            window = VehicleInspectionPolicy.windowFor(string(trip, "date"), string(trip, "time"));
        } catch (RuntimeException error) {
            diagnostics.warning("Trip date/time could not be parsed", error);
            callback.onError("The trip date or time is missing or invalid. Please contact dispatch.");
            return;
        }
        String plate = string(trip, "plateNumber");
        String vehicleKey = VehicleInspectionPolicy.normalizePlate(plate);
        if (vehicleKey.isEmpty()) {
            callback.onError("The car's plate number is missing. Please contact dispatch.");
            return;
        }
        boolean required = false;
        for (DataSnapshot scheduled : schedules.getChildren()) {
            if (!phone.equals(string(scheduled, "current/cellPhone"))
                    || !vehicleKey.equals(VehicleInspectionPolicy.normalizePlate(string(scheduled, "plateNumber")))
                    || VehicleInspectionPolicy.isExcluded(string(scheduled, "status"))) continue;
            try {
                VehicleInspectionPolicy.Window scheduledWindow = VehicleInspectionPolicy.windowFor(
                        string(scheduled, "date"), string(scheduled, "time"));
                if (window.sameAs(scheduledWindow)
                        && VehicleInspectionPolicy.isWithinPhotoCutoff(string(scheduled, "time"))) {
                    required = true;
                    break;
                }
            } catch (RuntimeException ignored) {
                // A malformed unrelated schedule must not prevent this trip's check.
            }
        }
        DatabaseReference reference = database.getReference(
                VehicleInspectionPolicy.inspectionPath(window, vehicleKey, uid));
        Requirement requirement = new Requirement(tripId, uid, string(trip, "current/driverName").trim(), phone, plate,
                string(trip, "transportUnit"), vehicleKey, window, required, reference, now, elapsed);
        diagnostics.debug("Inspection decision: date=" + window.date
                + "; period=" + window.period + "; plate=" + vehicleKey
                + "; scheduledTime=" + string(trip, "time") + "; required=" + required);
        if (!required) {
            callback.onResult(requirement);
            return;
        }
        FirebaseUser currentUser = FirebaseAuth.getInstance().getCurrentUser();
        diagnostics.debug("Reading saved car photos: path=" + reference
                + "; pathUid=" + uid + "; currentAuthUid="
                + (currentUser == null ? "none" : currentUser.getUid()));
        reference.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snapshot) {
                // A missing record is a successful read: the driver needs to take the photos.
                requirement.submitted = hasCompletePhotos(snapshot, requirement);
                diagnostics.debug("Saved inspection: exists=" + snapshot.exists()
                        + "; complete=" + requirement.submitted + "; period=" + window.period);
                callback.onResult(requirement);
            }

            @Override public void onCancelled(@NonNull DatabaseError error) {
                diagnostics.databaseError("Car photo read at " + reference, error);
                switch (error.getCode()) {
                    case DatabaseError.PERMISSION_DENIED:
                        diagnostics.warning("PERMISSION_DENIED: check the deployed RTDB rules for "
                                + "vehicleInspections/$date/$period/$normalizedPlate/$uid. "
                                + "The authenticated UID must be allowed to read this exact path. "
                                + "A local rules fragment does not update the deployed rules.", null);
                        callback.onError("Your account cannot access the car photos. Please contact your administrator.");
                        break;
                    case DatabaseError.EXPIRED_TOKEN:
                    case DatabaseError.INVALID_TOKEN:
                        callback.onError("Your session has expired. Please sign out and sign in again.");
                        break;
                    case DatabaseError.DISCONNECTED:
                    case DatabaseError.NETWORK_ERROR:
                    case DatabaseError.UNAVAILABLE:
                        callback.onError("Unable to connect to the car photos. Reconnect and try again.");
                        break;
                    default:
                        callback.onError("Unable to check the saved car photos. Please try again.");
                }
            }
        });
    }

    private static boolean hasCompletePhotos(DataSnapshot snapshot, Requirement requirement) {
        if (!"complete".equals(string(snapshot, "status"))
                || !"camera".equals(string(snapshot, "source"))
                || !requirement.uid.equals(string(snapshot, "driverId"))
                || !requirement.vehicleKey.equals(string(snapshot, "vehicleKey"))) return false;
        long[] capturedTimes = new long[VehicleInspectionPolicy.MEDIA_COUNT];
        for (int index = 0; index < VehicleInspectionPolicy.PHOTO_COUNT; index++) {
            String side = VehicleInspectionPolicy.SIDES[VehicleInspectionPolicy.sideIndex(index)];
            String photoKey = VehicleInspectionPolicy.photoKey(index);
            DataSnapshot photo = snapshot.child("photos").child(side).child(photoKey);
            String url = string(photo, "url");
            Long capturedAt = photo.child("capturedAt").getValue(Long.class);
            if (!url.startsWith("https://") || capturedAt == null) return false;
            capturedTimes[index] = capturedAt;
        }
        DataSnapshot video = snapshot.child("video");
        Long videoTime = video.child("capturedAt").getValue(Long.class);
        if (!string(video, "url").startsWith("https://") || videoTime == null) return false;
        capturedTimes[VehicleInspectionPolicy.VIDEO_INDEX] = videoTime;
        return VehicleInspectionPolicy.areMediaOnTime(requirement.window, capturedTimes,
                requirement.currentTimeMillis());
    }

    private static String string(DataSnapshot snapshot, String path) {
        String value = snapshot.child(path).getValue(String.class);
        return value == null ? "" : value;
    }

    /** Per-check diagnostics, enabled only in debuggable builds. Never logs tokens or phone numbers. */
    private static final class Diagnostics {
        private final boolean enabled;
        private final String prefix;
        private final long startedAt = SystemClock.elapsedRealtime();

        Diagnostics(Context context, String tripId) {
            enabled = (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            prefix = "check=" + NEXT_CHECK_ID.incrementAndGet() + "; trip=" + tripId + "; ";
        }

        void debug(String message) {
            if (enabled) Log.d(TAG, prefix + message + "; elapsedMillis=" + elapsedMillis());
        }

        void warning(String message, Throwable error) {
            if (enabled) Log.w(TAG, prefix + message + "; elapsedMillis=" + elapsedMillis(), error);
        }

        void databaseError(String operation, DatabaseError error) {
            warning(operation + " failed: code=" + error.getCode() + "; reason=" + error.getMessage()
                    + "; details=" + error.getDetails(), error.toException());
        }

        private long elapsedMillis() {
            return SystemClock.elapsedRealtime() - startedAt;
        }
    }

    public static final class Requirement {
        public final String tripId, uid, driverName, phone, plate, vehicle, vehicleKey;
        public final VehicleInspectionPolicy.Window window;
        public final boolean required;
        public final DatabaseReference reference;
        public boolean submitted;
        private final long serverTimeMillis, checkedAtElapsed;

        private Requirement(String tripId, String uid, String driverName, String phone, String plate, String vehicle,
                            String vehicleKey, VehicleInspectionPolicy.Window window, boolean required,
                            DatabaseReference reference, long serverTimeMillis, long checkedAtElapsed) {
            this.tripId = tripId;
            this.uid = uid;
            this.driverName = driverName;
            this.phone = phone;
            this.plate = plate;
            this.vehicle = vehicle;
            this.vehicleKey = vehicleKey;
            this.window = window;
            this.required = required;
            this.reference = reference;
            this.serverTimeMillis = serverTimeMillis;
            this.checkedAtElapsed = checkedAtElapsed;
        }

        public long currentTimeMillis() {
            return serverTimeMillis + SystemClock.elapsedRealtime() - checkedAtElapsed;
        }

        public String captureRestriction() {
            long now = currentTimeMillis();
            if (now < window.startMillis) return "Car photos can be taken from " + window.opensAt() + " (Manila time).";
            if (now > window.endMillis) return "The car-photo window closed at " + window.closesAt()
                    + " (Manila time). Please contact dispatch.";
            return null;
        }
    }
}
