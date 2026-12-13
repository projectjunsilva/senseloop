package kr.ac.cbnu.senseloop;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.naver.maps.geometry.LatLng;
import com.naver.maps.geometry.LatLngBounds;
import com.naver.maps.map.CameraPosition;
import com.naver.maps.map.CameraUpdate;
import com.naver.maps.map.MapView;
import com.naver.maps.map.NaverMap;
import com.naver.maps.map.NaverMapOptions;
import com.naver.maps.map.NaverMapSdk;
import com.naver.maps.map.overlay.Marker;
import com.naver.maps.map.overlay.PolygonOverlay;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Owns the map and foreground location subscription while the exploration map tab is visible. */
final class CampusMapPanel {
    static final int LOCATION_PERMISSION_REQUEST = 4721;
    private static final double MAX_ZOOM = 19.0;
    private static final double NAME_ZOOM = 17.0;
    private static final int MASK_LAYER = 10;
    private static final int PIN_LAYER = MASK_LAYER + 1;

    private final Activity activity;
    private final TextView sensorText;
    private final TextView status;
    private final Button fit;
    private final Button locate;
    private final Map<String, UiIntegrationContract.MissionItem> sensors = new LinkedHashMap<>();
    private final Map<String, Marker> markers = new LinkedHashMap<>();
    private MapView mapView;
    private NaverMap map;
    private LatLngBounds campus;
    private PolygonOverlay mask;
    private NaverMapSdk sdk;
    private NaverMapSdk.OnAuthFailedListener previousAuthListener;
    private FusedLocationProviderClient locationClient;
    private LocationCallback locationCallback;
    private Location myLocation;
    private String selectedSensor;
    private String sensorStatus = "탐험 장소를 불러오는 중이에요.";
    private String locationStatus = "";
    private String mapError;
    private boolean started;
    private boolean resumed;
    private boolean centerOnLocation;

    CampusMapPanel(Activity activity, View panel) {
        this.activity = activity;
        sensorText = panel.findViewById(R.id.txtCampusSensor);
        status = panel.findViewById(R.id.txtCampusMapStatus);
        fit = panel.findViewById(R.id.btnFitCampus);
        locate = panel.findViewById(R.id.btnMapMyLocation);
        fit.setEnabled(false);
        locate.setEnabled(false);
        fit.setOnClickListener(v -> fitCampus());
        locate.setOnClickListener(v -> requestMyLocation());
        panel.findViewById(R.id.txtCampusBoundaryCredit).setOnClickListener(v -> activity.startActivity(
                new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))));

        if (!BuildConfig.SENSELOOP_NAVER_MAP_CONFIGURED) {
            mapError = "이 빌드에는 네이버 지도 Client ID가 설정되지 않았어요.";
            updateText();
            return;
        }
        try {
            List<LatLng> boundary = readBoundary();
            campus = LatLngBounds.from(boundary);
            mask = new PolygonOverlay(Arrays.asList(new LatLng(36.50, 127.30), new LatLng(36.50, 127.61),
                    new LatLng(36.75, 127.61), new LatLng(36.75, 127.30)));
            mask.setHoles(Collections.singletonList(boundary));
            mask.setColor(Color.WHITE);
            mask.setOutlineWidth(0);
            mask.setGlobalZIndex(MASK_LAYER);
        } catch (IOException | IllegalArgumentException invalidBoundary) {
            mapError = "캠퍼스 경계를 불러올 수 없어요.";
            updateText();
            return;
        }

        FrameLayout host = panel.findViewById(R.id.campusMapHost);
        sdk = NaverMapSdk.getInstance(activity);
        previousAuthListener = sdk.getOnAuthFailedListener();
        sdk.setOnAuthFailedListener(error -> activity.runOnUiThread(() -> {
            if (mapView == null) return;
            mapError = "네이버 지도 인증에 실패했어요. 앱에 등록된 Client ID를 확인해 주세요.";
            fit.setEnabled(false);
            locate.setEnabled(false);
            stopLocation();
            updateText();
        }));
        mapView = new MapView(activity, new NaverMapOptions()
                .camera(new CameraPosition(campus.getCenter(), 16)));
        host.addView(mapView, new FrameLayout.LayoutParams(-1, -1));
        mapView.onCreate(null);
        mapView.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (map != null && (r - l != oldR - oldL || b - t != oldB - oldT)) fitCampus();
        });
        mapView.getMapAsync(this::onMapReady);
        updateText();
    }

    private List<LatLng> readBoundary() throws IOException {
        List<LatLng> points = new ArrayList<>();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                activity.getResources().openRawResource(R.raw.gaesin_campus_boundary), StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                if (line.trim().isEmpty() || line.startsWith("#")) continue;
                String[] point = line.split(",", -1);
                if (point.length != 2) throw new IOException("Invalid campus boundary");
                points.add(new LatLng(Double.parseDouble(point[0]), Double.parseDouble(point[1])));
            }
        }
        if (points.size() < 3) throw new IOException("Missing campus boundary");
        return points;
    }

    private void onMapReady(NaverMap ready) {
        if (mapView == null || mapError != null) return;
        map = ready;
        map.setExtent(campus);
        map.setMaxZoom(MAX_ZOOM);
        map.getUiSettings().setZoomControlEnabled(true);
        map.getUiSettings().setTiltGesturesEnabled(false);
        map.getUiSettings().setRotateGesturesEnabled(false);
        mask.setMap(map);
        map.getLocationOverlay().setGlobalZIndex(PIN_LAYER + 1);
        fit.setEnabled(true);
        locate.setEnabled(true);
        fitCampus();
        renderMarkers();
        startLocation();
        updateText();
    }

    private void fitCampus() {
        if (map == null || mapView.getWidth() <= 0 || mapView.getHeight() <= 0) return;
        NaverMap fitted = map;
        int pad = Math.min(Math.round(18 * activity.getResources().getDisplayMetrics().density),
                Math.min(mapView.getWidth(), mapView.getHeight()) / 8);
        fitted.setMinZoom(9);
        fitted.moveCamera(CameraUpdate.fitBounds(campus, pad).finishCallback(() -> {
            if (map == fitted) fitted.setMinZoom(fitted.getCameraPosition().zoom);
        }));
    }

    void setMissions(List<UiIntegrationContract.MissionItem> recommended,
                     List<UiIntegrationContract.MissionItem> manual, boolean loadFailed) {
        sensors.clear();
        addMissions(recommended);
        addMissions(manual);
        if (!sensors.containsKey(selectedSensor)) selectedSensor = null;
        if (loadFailed) {
            sensorStatus = sensors.isEmpty() ? "탐험 장소를 불러오지 못했어요. 지도 탭을 다시 눌러 주세요."
                    : "일부 탐험 장소를 불러오지 못했어요. 지도 탭을 다시 눌러 주세요.";
        } else if (recommended == null || manual == null) {
            sensorStatus = "탐험 장소를 불러오는 중이에요.";
        } else {
            sensorStatus = sensors.isEmpty() ? "지도에 표시할 탐험 장소가 없어요." : "";
        }
        renderMarkers();
        updateText();
    }

    private void addMissions(List<UiIntegrationContract.MissionItem> missions) {
        if (missions == null) return;
        for (UiIntegrationContract.MissionItem sensor : missions) {
            if (sensor.latitude == null || sensor.longitude == null
                    || !(Math.abs(sensor.latitude) <= 90 && Math.abs(sensor.longitude) <= 180)) continue;
            sensors.put(sensor.sensorId, sensor);
        }
    }

    private void renderMarkers() {
        if (map == null) return;
        for (Marker marker : markers.values()) marker.setMap(null);
        markers.clear();
        for (UiIntegrationContract.MissionItem sensor : sensors.values()) {
            Marker marker = new Marker();
            marker.setPosition(new LatLng(sensor.latitude, sensor.longitude));
            marker.setCaptionText(sensor.locationName);
            marker.setGlobalZIndex(PIN_LAYER);
            highlight(marker, sensor.sensorId.equals(selectedSensor));
            marker.setOnClickListener(overlay -> {
                Marker previous = markers.get(selectedSensor);
                if (previous != null) highlight(previous, false);
                selectedSensor = sensor.sensorId;
                highlight(marker, true);
                updateText();
                return true;
            });
            marker.setMap(map);
            markers.put(sensor.sensorId, marker);
        }
    }

    private void highlight(Marker marker, boolean selected) {
        marker.setZIndex(selected ? 1 : 0);
        marker.setCaptionMinZoom(selected ? 0 : NAME_ZOOM);
        marker.setForceShowCaption(selected);
    }

    private void updateText() {
        UiIntegrationContract.MissionItem picked = sensors.get(selectedSensor);
        String label = picked == null ? "핀을 눌러 센서 위치를 확인해요." : picked.locationName;
        if (picked != null && myLocation != null) {
            float[] meters = new float[1];
            Location.distanceBetween(myLocation.getLatitude(), myLocation.getLongitude(),
                    picked.latitude, picked.longitude, meters);
            label += " · 직선 약 " + Math.round(meters[0]) + "m";
        }
        sensorText.setText(label);
        if (mapError != null) status.setText(mapError);
        else status.setText((sensorStatus + "\n" + locationStatus).trim());
        status.setVisibility(status.getText().length() == 0 ? View.INVISIBLE : View.VISIBLE);
    }

    private boolean canLocate() {
        return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean locationEnabled() {
        LocationManager manager = activity.getSystemService(LocationManager.class);
        if (Build.VERSION.SDK_INT >= 28) return manager.isLocationEnabled();
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void requestMyLocation() {
        if (!canLocate()) {
            activity.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_PERMISSION_REQUEST);
            return;
        }
        centerOnLocation = true;
        if (myLocation == null) startLocation();
        else showLocation(myLocation);
    }

    void onLocationPermissionResult() {
        if (canLocate()) {
            centerOnLocation = true;
            startLocation();
        } else {
            locationStatus = "내 위치를 표시하려면 위치 권한이 필요해요.";
            updateText();
        }
    }

    @SuppressLint("MissingPermission")
    private void startLocation() {
        if (!resumed || map == null || mapError != null || locationCallback != null) return;
        if (!canLocate()) {
            locationStatus = "내 위치 버튼으로 위치 권한을 허용할 수 있어요.";
        } else if (!locationEnabled()) {
            locationStatus = "휴대폰의 위치 서비스를 켜 주세요.";
        } else {
            if (locationClient == null) locationClient = LocationServices.getFusedLocationProviderClient(activity);
            locationStatus = "내 위치를 찾는 중이에요.";
            LocationCallback callback = new LocationCallback() {
                @Override public void onLocationResult(LocationResult result) {
                    if (locationCallback == this && resumed && result.getLastLocation() != null) {
                        showLocation(result.getLastLocation());
                    }
                }
            };
            locationCallback = callback;
            LocationRequest request = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2_000)
                    .setMinUpdateIntervalMillis(1_000).setMaxUpdateAgeMillis(5_000).build();
            try {
                locationClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
                        .addOnFailureListener(error -> {
                            if (locationCallback == callback) {
                                locationCallback = null;
                                locationStatus = "내 위치를 가져올 수 없어요.";
                                updateText();
                            }
                        });
            } catch (SecurityException permissionChanged) {
                locationCallback = null;
                locationStatus = "내 위치를 표시하려면 위치 권한이 필요해요.";
            }
        }
        updateText();
    }

    private void showLocation(Location location) {
        myLocation = location;
        LatLng position = new LatLng(location.getLatitude(), location.getLongitude());
        map.getLocationOverlay().setPosition(position);
        map.getLocationOverlay().setCircleRadius(location.hasAccuracy() ? Math.round(location.getAccuracy()) : 0);
        map.getLocationOverlay().setVisible(true);
        boolean withinView = campus.contains(position);
        locationStatus = withinView ? "" : "현재 위치가 캠퍼스 지도 범위 밖이에요.";
        if (centerOnLocation && withinView) map.moveCamera(CameraUpdate.scrollTo(position));
        centerOnLocation = false;
        updateText();
    }

    private void stopLocation() {
        if (locationCallback != null) {
            locationClient.removeLocationUpdates(locationCallback);
            locationCallback = null;
        }
        myLocation = null;
        centerOnLocation = false;
        if (map != null) map.getLocationOverlay().setVisible(false);
    }

    void start() {
        if (mapView != null && !started) {
            mapView.onStart();
            started = true;
        }
    }

    void resume() {
        if (mapView != null && started && !resumed) {
            mapView.onResume();
            resumed = true;
            startLocation();
        }
    }

    void pause() {
        if (resumed) {
            resumed = false;
            stopLocation();
            mapView.onPause();
        }
    }

    void stop() {
        pause();
        if (started) {
            mapView.onStop();
            started = false;
        }
    }

    void onLowMemory() {
        if (mapView != null) mapView.onLowMemory();
    }

    void destroy() {
        stop();
        if (mapView != null) {
            for (Marker marker : markers.values()) marker.setMap(null);
            if (map != null) mask.setMap(null);
            map = null;
            sdk.setOnAuthFailedListener(previousAuthListener);
            mapView.onDestroy();
            mapView = null;
        }
    }
}
