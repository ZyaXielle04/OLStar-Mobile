package com.zyacodes.olstar.drivers;

import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.location.Address;
import android.location.Geocoder;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.cloudinary.android.MediaManager;
import com.cloudinary.android.callback.ErrorInfo;
import com.cloudinary.android.callback.UploadCallback;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationServices;
import com.google.firebase.database.*;
import com.zyacodes.olstar.R;
import com.zyacodes.olstar.adapters.TripAdapter;
import com.zyacodes.olstar.models.TripModel;
import com.zyacodes.olstar.utils.VehicleInspectionRepository;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TripsActivity extends AppCompatActivity {

    private static final String KEY_PHOTO_URI = "state_photo_uri";
    private static final String KEY_PHOTO_TYPE = "state_photo_type";
    private static final String KEY_PHOTO_TRIP_ID = "state_photo_trip_id";

    // Longest side (px) of the annotated photo that gets saved + uploaded
    private static final int MAX_PHOTO_SIDE = 2048;

    private RecyclerView rvTrips;
    private TripAdapter adapter;
    private List<Object> combinedList;
    private TextView tvEmpty;
    private DatabaseReference schedulesRef;
    private DatabaseReference rfidRef;
    private ValueEventListener schedulesListener;
    private ValueEventListener rfidListener;
    private DataSnapshot lastSchedulesSnapshot;
    private String driverPhone;

    private final ZoneId PH_ZONE = ZoneId.of("Asia/Manila");

    private Uri currentPhotoUri;
    private String currentPhotoType;
    private TripModel currentTripForPhoto;
    private String pendingTripIdForPhoto;
    private boolean awaitingPhotoResult;
    private ActivityResultLauncher<Intent> cameraLauncher;
    private ActivityResultLauncher<Intent> inspectionLauncher;
    private boolean checkingInspection;
    private TripModel pendingInspectionTrip;
    private String pendingInspectionPhotoType;

    private LinearLayout navDashboard, navTrips, navRequests, navSettings, navHistory;
    private static final int REQUEST_CAMERA_PERMISSION = 101;
    private TextView tvDate;

    private FusedLocationProviderClient fusedLocationClient;

    // Background work (image annotation, geocoding, saving)
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    // RFID data cache
    private Map<String, RFIDCardData> rfidCache = new HashMap<>();

    private static class RFIDCardData {
        double balance;
        long lastUpdated;
        RFIDCardData(double balance, long lastUpdated) {
            this.balance = balance;
            this.lastUpdated = lastUpdated;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_trips);

        // Restore photo state if the activity was recreated while the camera was open
        if (savedInstanceState != null) {
            String uriStr = savedInstanceState.getString(KEY_PHOTO_URI);
            if (uriStr != null) currentPhotoUri = Uri.parse(uriStr);
            currentPhotoType = savedInstanceState.getString(KEY_PHOTO_TYPE);
            pendingTripIdForPhoto = savedInstanceState.getString(KEY_PHOTO_TRIP_ID);
        }

        rvTrips = findViewById(R.id.rvTrips);
        rvTrips.setLayoutManager(new LinearLayoutManager(this));

        tvEmpty = findViewById(R.id.tvEmpty);
        tvDate = findViewById(R.id.tvDate);

        combinedList = new ArrayList<>();
        adapter = new TripAdapter(this, combinedList, this::onTakePhoto, this::onClientNoShow);
        rvTrips.setAdapter(adapter);

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this);

        initViews();
        setupBottomNavigation();
        if (!loadUserFromPrefs()) return;
        setupFirebase();
        loadRFIDDataAndTrips();
        initCloudinary();
        initCameraLauncher();
        inspectionLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            TripModel trip = pendingInspectionTrip;
            String photoType = pendingInspectionPhotoType;
            pendingInspectionTrip = null;
            pendingInspectionPhotoType = null;
            if (result.getResultCode() == RESULT_OK && trip != null && photoType != null) {
                onTakePhoto(trip, photoType);
            }
        });
        displayCurrentDate();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentPhotoUri != null) outState.putString(KEY_PHOTO_URI, currentPhotoUri.toString());
        if (currentPhotoType != null) outState.putString(KEY_PHOTO_TYPE, currentPhotoType);
        String tripId = currentTripForPhoto != null ? currentTripForPhoto.getTripId() : pendingTripIdForPhoto;
        if (tripId != null) outState.putString(KEY_PHOTO_TRIP_ID, tripId);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (schedulesRef != null && schedulesListener != null) schedulesRef.removeEventListener(schedulesListener);
        if (rfidRef != null && rfidListener != null) rfidRef.removeEventListener(rfidListener);
        bgExecutor.shutdown();
    }

    private void onClientNoShow(TripModel trip) {
        Toast.makeText(this, "Processing no show for Trip #" + trip.getTripNumber() + "...", Toast.LENGTH_SHORT).show();

        schedulesRef.child(trip.getTripId())
                .child("clientNoShow")
                .setValue(true)
                .addOnSuccessListener(aVoid -> {
                    trip.setNoShow(true);
                    adapter.notifyDataSetChanged();
                    Toast.makeText(TripsActivity.this, "✅ Trip #" + trip.getTripNumber() + " marked as Client No Show", Toast.LENGTH_LONG).show();
                })
                .addOnFailureListener(e -> Toast.makeText(TripsActivity.this, "Failed to mark no show: " + e.getMessage(), Toast.LENGTH_SHORT).show());
    }

    private void displayCurrentDate() {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy", Locale.US);
        tvDate.setText(LocalDate.now(PH_ZONE).format(formatter));
    }

    private void initViews() {
        navDashboard = findViewById(R.id.navDashboard);
        navTrips = findViewById(R.id.navTrips);
        navRequests = findViewById(R.id.navRequests);
        navSettings = findViewById(R.id.navSettings);
        navHistory = findViewById(R.id.navHistory);
    }

    private void setupBottomNavigation() {
        navDashboard.setOnClickListener(v -> {
            startActivity(new Intent(this, DashboardActivity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            finish();
        });

        navHistory.setOnClickListener(v -> {
            startActivity(new Intent(this, HistoryActivity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            finish();
        });

        navRequests.setOnClickListener(v -> {
            startActivity(new Intent(this, RequestsActivity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            finish();
        });

        navSettings.setOnClickListener(v -> {
            startActivity(new Intent(this, SettingsActivity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            finish();
        });
    }

    /** @return false if there is no logged-in driver (activity is finishing) */
    private boolean loadUserFromPrefs() {
        driverPhone = getSharedPreferences("login", MODE_PRIVATE).getString("phone", null);
        if (driverPhone == null) {
            Toast.makeText(this, "Session expired. Please login again.", Toast.LENGTH_LONG).show();
            finish();
            return false;
        }
        return true;
    }

    private void setupFirebase() {
        FirebaseDatabase db = FirebaseDatabase.getInstance("https://olstar-5e642-default-rtdb.asia-southeast1.firebasedatabase.app/");
        schedulesRef = db.getReference("schedules");
        rfidRef = db.getReference("rfidCards");
    }

    private void loadRFIDDataAndTrips() {
        rfidListener = new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot rfidSnapshot) {
                rfidCache.clear();
                for (DataSnapshot cardSnapshot : rfidSnapshot.getChildren()) {
                    String plateNumber = cardSnapshot.child("plateNumber").getValue(String.class);
                    if (plateNumber != null && !plateNumber.isEmpty()) {
                        Double balance = cardSnapshot.child("balance").getValue(Double.class);
                        Long lastUpdated = cardSnapshot.child("lastUpdated").getValue(Long.class);
                        rfidCache.put(plateNumber, new RFIDCardData(balance != null ? balance : 0.0, lastUpdated != null ? lastUpdated : 0L));
                    }
                }
                // Rebuild the list with the new RFID data (no extra listeners attached)
                if (lastSchedulesSnapshot != null) buildTrips(lastSchedulesSnapshot);
            }

            @Override
            public void onCancelled(@NonNull DatabaseError error) {
                Toast.makeText(TripsActivity.this, "Failed to load RFID data", Toast.LENGTH_SHORT).show();
            }
        };
        rfidRef.addValueEventListener(rfidListener);

        // Attached once; rebuilds whenever schedules change
        schedulesListener = new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snapshot) {
                lastSchedulesSnapshot = snapshot;
                buildTrips(snapshot);
            }

            @Override
            public void onCancelled(@NonNull DatabaseError error) {
                Toast.makeText(TripsActivity.this, error.getMessage(), Toast.LENGTH_LONG).show();
            }
        };
        schedulesRef.addValueEventListener(schedulesListener);
    }

    private void buildTrips(DataSnapshot snapshot) {
        LocalDate today = LocalDate.now(PH_ZONE);
        LocalDate tomorrow = today.plusDays(1);
        LocalDate yesterday = today.minusDays(1);

        DateTimeFormatter timeFormatter = DateTimeFormatter.ofPattern("h:mma", Locale.US);
        DateTimeFormatter dateDisplayFormatter = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US);

        List<TripModel> allTodayTrips = new ArrayList<>();
        List<TripModel> allTomorrowTrips = new ArrayList<>();
        List<TripModel> allYesterdayTrips = new ArrayList<>();
        List<TripModel> activeTodayTrips = new ArrayList<>();
        List<TripModel> activeTomorrowTrips = new ArrayList<>();
        List<TripModel> activeYesterdayTrips = new ArrayList<>();

        for (DataSnapshot sched : snapshot.getChildren()) {
            String phone = sched.child("current").child("cellPhone").getValue(String.class);
            if (phone == null || !phone.equals(driverPhone)) continue;

            String dateStr = sched.child("date").getValue(String.class);
            String status = sched.child("status").getValue(String.class);
            if (dateStr == null) continue;

            LocalDate tripDate;
            try {
                tripDate = LocalDate.parse(dateStr);
            } catch (Exception e) {
                continue;
            }

            String plateNumber = sched.child("plateNumber").getValue(String.class);
            RFIDCardData rfidData = rfidCache.get(plateNumber);
            double rfidBalance = rfidData != null ? rfidData.balance : 0.0;
            long rfidLastUpdated = rfidData != null ? rfidData.lastUpdated : 0L;

            TripModel trip = new TripModel(
                    sched.getKey(),
                    sched.child("pickup").getValue(String.class),
                    sched.child("dropOff").getValue(String.class),
                    status,
                    dateStr,
                    sched.child("time").getValue(String.class),
                    sched.child("flightNumber").getValue(String.class),
                    sched.child("clientName").getValue(String.class),
                    sched.child("tripType").getValue(String.class),
                    sched.child("driverRate").getValue(String.class),
                    sched.child("contactNumber").getValue(String.class),
                    sched.child("current").child("driverName").getValue(String.class),
                    driverPhone,
                    sched.child("transportUnit").getValue(String.class),
                    sched.child("unitType").getValue(String.class),
                    plateNumber,
                    sched.child("color").getValue(String.class),
                    rfidBalance,
                    rfidLastUpdated,
                    sched.child("company").getValue(String.class),
                    sched.child("pax").getValue(String.class)
            );

            boolean isIncomplete = status != null && !"Completed".equalsIgnoreCase(status) && !"Cancelled".equalsIgnoreCase(status) && !"No Show".equalsIgnoreCase(status);

            if (tripDate.equals(yesterday)) {
                allYesterdayTrips.add(trip);
                if (isIncomplete) activeYesterdayTrips.add(trip);
            } else if (tripDate.equals(today)) {
                allTodayTrips.add(trip);
                if (isIncomplete) activeTodayTrips.add(trip);
            } else if (tripDate.equals(tomorrow)) {
                allTomorrowTrips.add(trip);
                if (isIncomplete) activeTomorrowTrips.add(trip);
            }
        }

        sortTripsByTime(allYesterdayTrips, timeFormatter);
        sortTripsByTime(allTodayTrips, timeFormatter);
        sortTripsByTime(allTomorrowTrips, timeFormatter);
        sortTripsByTime(activeYesterdayTrips, timeFormatter);
        sortTripsByTime(activeTodayTrips, timeFormatter);
        sortTripsByTime(activeTomorrowTrips, timeFormatter);

        int tripNumber = 1;
        for (TripModel trip : allYesterdayTrips) trip.setTripNumber(tripNumber++);
        tripNumber = 1;
        for (TripModel trip : allTodayTrips) trip.setTripNumber(tripNumber++);
        tripNumber = 1;
        for (TripModel trip : allTomorrowTrips) trip.setTripNumber(tripNumber++);

        combinedList.clear();
        if (!activeYesterdayTrips.isEmpty()) {
            combinedList.add("YESTERDAY'S TRIPS (Ongoing) - " + yesterday.format(dateDisplayFormatter));
            combinedList.addAll(activeYesterdayTrips);
        }
        if (!activeTodayTrips.isEmpty()) {
            combinedList.add("TODAY'S TRIPS - " + today.format(dateDisplayFormatter));
            combinedList.addAll(activeTodayTrips);
        }
        if (!activeTomorrowTrips.isEmpty()) {
            combinedList.add("TOMORROW'S TRIPS - " + tomorrow.format(dateDisplayFormatter));
            combinedList.addAll(activeTomorrowTrips);
        }

        adapter.notifyDataSetChanged();
        tvEmpty.setVisibility(combinedList.isEmpty() ? TextView.VISIBLE : TextView.GONE);
        rvTrips.setVisibility(combinedList.isEmpty() ? RecyclerView.GONE : RecyclerView.VISIBLE);

        // If a photo result arrived before the trips were loaded (activity was recreated), finish it now
        tryProcessPhotoResult();
    }

    private void sortTripsByTime(List<TripModel> trips, DateTimeFormatter timeFormatter) {
        Collections.sort(trips, (t1, t2) -> {
            try {
                String time1 = t1.getTime().replace("12Noon", "12:00PM").toUpperCase().trim();
                String time2 = t2.getTime().replace("12Noon", "12:00PM").toUpperCase().trim();
                LocalTime lt1 = LocalTime.parse(time1, timeFormatter);
                LocalTime lt2 = LocalTime.parse(time2, timeFormatter);
                return lt1.compareTo(lt2);
            } catch (Exception e) {
                return 0;
            }
        });
    }

    private TripModel findTripById(String tripId) {
        if (tripId == null) return null;
        for (Object item : combinedList) {
            if (item instanceof TripModel && tripId.equals(((TripModel) item).getTripId())) {
                return (TripModel) item;
            }
        }
        return null;
    }

    private void initCloudinary() {
        try {
            Map<String, Object> config = new HashMap<>();
            config.put("cloud_name", "udxn9y84");
            config.put("api_key", "861863773576875");
            MediaManager.init(this, config);
        } catch (IllegalStateException ignored) {}
    }

    private void initCameraLauncher() {
        cameraLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() == RESULT_OK && currentPhotoUri != null && currentPhotoType != null) {
                awaitingPhotoResult = true;
                tryProcessPhotoResult();
            } else {
                Toast.makeText(this, "Photo is required!", Toast.LENGTH_SHORT).show();
            }
        });
    }

    /**
     * Continues the photo flow once we know which trip the photo belongs to.
     * Normally the trip is already in memory. If the activity was recreated while the camera
     * was open, the trip is looked up again after the schedules have loaded.
     */
    private void tryProcessPhotoResult() {
        if (!awaitingPhotoResult) return;
        if (currentTripForPhoto == null) currentTripForPhoto = findTripById(pendingTripIdForPhoto);
        if (currentTripForPhoto == null) return; // trips not loaded yet; buildTrips() will call us again
        awaitingPhotoResult = false;
        fetchCoordinatesAndAnnotate();
    }

    private void fetchCoordinatesAndAnnotate() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            fusedLocationClient.getLastLocation().addOnSuccessListener(location -> {
                if (location != null) {
                    annotateAndSavePhoto(location.getLatitude(), location.getLongitude());
                } else {
                    annotateAndSavePhoto(null, null);
                }
            }).addOnFailureListener(e -> annotateAndSavePhoto(null, null));
        } else {
            annotateAndSavePhoto(null, null);
        }
    }

    /** Heavy work (geocoding, decoding, drawing, saving) runs off the main thread. */
    private void annotateAndSavePhoto(final Double lat, final Double lng) {
        final Uri src = currentPhotoUri;
        final TripModel trip = currentTripForPhoto;
        final String type = currentPhotoType;
        final String dateTime = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());

        Toast.makeText(this, "Processing photo...", Toast.LENGTH_SHORT).show();

        bgExecutor.execute(() -> {
            String coordinates;
            if (lat != null && lng != null) {
                coordinates = lat + ", " + lng + " (" + getAddressFromCoordinates(lat, lng) + ")";
            } else {
                coordinates = "Unknown Location";
            }

            Bitmap annotatedBitmap = burnTextOnImage(src, trip.getDriverName(), trip.getClientName(), dateTime, coordinates);
            if (annotatedBitmap == null) {
                runOnUiThread(() -> Toast.makeText(this, "Failed to annotate image", Toast.LENGTH_SHORT).show());
                return;
            }

            try {
                File annotatedFile = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "OLStar/ANNOTATED_" + System.currentTimeMillis() + ".jpg");
                File parent = annotatedFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(annotatedFile)) {
                    annotatedBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
                    out.flush();
                }
                annotatedBitmap.recycle();

                saveImageToGallery(annotatedFile);
                final Uri annotatedUri = Uri.fromFile(annotatedFile);

                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    currentPhotoUri = annotatedUri;
                    uploadPhotoToCloudinary(trip, type, annotatedUri);
                });
            } catch (IOException e) {
                e.printStackTrace();
                runOnUiThread(() -> Toast.makeText(this, "Failed to save annotated image", Toast.LENGTH_SHORT).show());
            }
        });
    }

    /**
     * Decodes a downscaled, mutable copy of the image (longest side <= maxSide)
     * and applies EXIF rotation. Avoids loading the full 12MP photo into memory.
     */
    private Bitmap decodeSampled(Uri uri, int maxSide) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inMutable = true;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            bmp = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bmp == null) return null;

        // Respect EXIF rotation
        int degrees = 0;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in != null) {
                int orientation = new ExifInterface(in).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
                else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
                else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
            }
        } catch (Exception ignored) {}

        if (degrees != 0) {
            Matrix m = new Matrix();
            m.postRotate(degrees);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            bmp = rotated;
        }

        if (!bmp.isMutable()) {
            Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, true);
            bmp.recycle();
            bmp = copy;
        }
        return bmp;
    }

    private Bitmap burnTextOnImage(Uri photoUri, String driverName, String clientName, String dateTime, String coordinates) {
        try {
            Bitmap bmp = decodeSampled(photoUri, MAX_PHOTO_SIDE);
            if (bmp == null) return null;

            Canvas canvas = new Canvas(bmp);
            float w = bmp.getWidth();

            // Sizes scale with the image width (the old fixed 125px was tuned for a 3060px-wide photo)
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK);
            paint.setTextSize(w * 0.04f);
            paint.setShadowLayer(w * 0.008f, w * 0.003f, w * 0.003f, Color.WHITE);
            float padding = w * 0.013f;
            float gap = w * 0.01f;

            List<String> lines = Arrays.asList(
                    "Driver: " + driverName,
                    "Client: " + clientName,
                    "Date: " + dateTime,
                    "Coordinates: " + coordinates);

            float y = bmp.getHeight() - padding;
            for (int i = lines.size() - 1; i >= 0; i--) {
                List<String> wrapped = wrapText(lines.get(i), paint, w - 2 * padding);
                for (int j = wrapped.size() - 1; j >= 0; j--) {
                    String wrapLine = wrapped.get(j);
                    float textWidth = paint.measureText(wrapLine);
                    float x = w - textWidth - padding;
                    canvas.drawText(wrapLine, x, y, paint);
                    y -= paint.getTextSize() + gap;
                }
            }
            return bmp;
        } catch (IOException | OutOfMemoryError e) {
            e.printStackTrace();
            return null;
        }
    }

    private List<String> wrapText(String text, Paint paint, float maxWidth) {
        List<String> lines = new ArrayList<>();
        String[] words = text.split(" ");
        StringBuilder line = new StringBuilder();
        for (String word : words) {
            if (paint.measureText(line + " " + word) > maxWidth) {
                if (line.length() > 0) lines.add(line.toString());
                line = new StringBuilder(word);
            } else {
                if (line.length() > 0) line.append(" ");
                line.append(word);
            }
        }
        if (line.length() > 0) lines.add(line.toString());
        return lines;
    }

    /** Blocking network call: only call from a background thread. */
    private String getAddressFromCoordinates(double latitude, double longitude) {
        try {
            Geocoder geocoder = new Geocoder(this, Locale.getDefault());
            List<Address> addresses = geocoder.getFromLocation(latitude, longitude, 1);
            if (addresses != null && !addresses.isEmpty()) {
                Address address = addresses.get(0);
                StringBuilder sb = new StringBuilder();
                if (address.getThoroughfare() != null) sb.append(address.getThoroughfare()).append(", ");
                if (address.getLocality() != null) sb.append(address.getLocality()).append(", ");
                if (address.getAdminArea() != null) sb.append(address.getAdminArea()).append(", ");
                if (address.getCountryName() != null) sb.append(address.getCountryName());
                return sb.toString();
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
        return "Unknown Location";
    }

    public void onTakePhoto(TripModel trip, String photoType) {
        if (checkingInspection) return;
        checkingInspection = true;
        VehicleInspectionRepository.check(this, trip.getTripId(), new VehicleInspectionRepository.Callback() {
            @Override public void onResult(VehicleInspectionRepository.Requirement requirement) {
                checkingInspection = false;
                if (isDestroyed() || isFinishing()) return;
                if (requirement.required && !requirement.submitted) {
                    String restriction = requirement.captureRestriction();
                    if (restriction != null) {
                        Toast.makeText(TripsActivity.this, restriction, Toast.LENGTH_LONG).show();
                        return;
                    }
                    pendingInspectionTrip = trip;
                    pendingInspectionPhotoType = photoType;
                    Toast.makeText(TripsActivity.this, R.string.vehicle_photo_required, Toast.LENGTH_LONG).show();
                    inspectionLauncher.launch(new Intent(TripsActivity.this, VehicleInspectionActivity.class)
                            .putExtra(VehicleInspectionActivity.EXTRA_TRIP_ID, trip.getTripId()));
                    return;
                }
                requestTripPhoto(trip, photoType);
            }

            @Override public void onError(String message) {
                checkingInspection = false;
                if (!isDestroyed() && !isFinishing()) {
                    Toast.makeText(TripsActivity.this, message, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void requestTripPhoto(TripModel trip, String photoType) {
        currentTripForPhoto = trip;
        pendingTripIdForPhoto = trip.getTripId();
        currentPhotoType = photoType;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION);
        } else {
            openCamera(trip, photoType);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        if (requestCode == REQUEST_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && currentTripForPhoto != null && currentPhotoType != null) {
                openCamera(currentTripForPhoto, currentPhotoType);
            } else {
                Toast.makeText(this, "Camera permission is required to take a photo.", Toast.LENGTH_SHORT).show();
            }
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void openCamera(TripModel trip, String photoType) {
        try {
            File photoFile = createImageFile();
            currentPhotoUri = FileProvider.getUriForFile(this, getPackageName() + ".provider", photoFile);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, currentPhotoUri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            cameraLauncher.launch(i);
        } catch (IOException e) {
            e.printStackTrace();
            Toast.makeText(this, "Cannot open camera", Toast.LENGTH_SHORT).show();
        }
    }

    private File createImageFile() throws IOException {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "OLStar");
        if (!dir.exists()) dir.mkdirs();
        return File.createTempFile("PHOTO_" + ts, ".jpg", dir);
    }

    /**
     * Copies the annotated photo into the public gallery (Pictures/OLStar).
     * Android 10+ uses MediaStore; older versions use the media scanner.
     * Safe to call from a background thread.
     */
    private void saveImageToGallery(File file) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, file.getName());
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OLStar");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);

                Uri item = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (item == null) return;

                try (OutputStream os = getContentResolver().openOutputStream(item);
                     InputStream is = new FileInputStream(file)) {
                    if (os == null) return;
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }

                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(item, values, null, null);
            } else {
                Intent mediaScanIntent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
                mediaScanIntent.setData(Uri.fromFile(file));
                sendBroadcast(mediaScanIntent);
            }
            runOnUiThread(() -> Toast.makeText(this, "Saved to gallery", Toast.LENGTH_SHORT).show());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void uploadPhotoToCloudinary(TripModel trip, String photoType, Uri uri) {
        MediaManager.get().upload(uri).unsigned("OLStar").callback(new UploadCallback() {
            @Override public void onSuccess(String requestId, Map resultData) {
                String url = resultData.get("secure_url").toString();
                schedulesRef.child(trip.getTripId()).child("PhotoUrl").child(photoType).setValue(url).addOnSuccessListener(aVoid -> {
                    String newStatus = getNextStatus(trip.getStatus());
                    schedulesRef.child(trip.getTripId()).child("status").setValue(newStatus).addOnSuccessListener(v -> {
                        trip.setStatus(newStatus);
                        for (int i = 0; i < combinedList.size(); i++) {
                            Object item = combinedList.get(i);
                            if (item instanceof TripModel && ((TripModel) item).getTripId().equals(trip.getTripId())) {
                                adapter.notifyItemChanged(i);
                                break;
                            }
                        }
                        Toast.makeText(TripsActivity.this, "Photo uploaded & status updated to " + newStatus, Toast.LENGTH_SHORT).show();
                    });
                });
            }
            @Override public void onError(String requestId, ErrorInfo error) { Toast.makeText(TripsActivity.this, "Upload failed!", Toast.LENGTH_SHORT).show(); }
            @Override public void onStart(String requestId) {}
            @Override public void onProgress(String requestId, long bytes, long totalBytes) {}
            @Override public void onReschedule(String requestId, ErrorInfo error) {}
        }).dispatch();
    }

    private String getNextStatus(String currentStatus) {
        switch (currentStatus) {
            case "Pending": return "Confirmed";
            case "Confirmed": return "Arrived";
            case "Arrived": return "On Route";
            case "On Route": return "Completed";
            default: return currentStatus;
        }
    }
}