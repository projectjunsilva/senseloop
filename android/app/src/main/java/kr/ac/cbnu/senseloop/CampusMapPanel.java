package kr.ac.cbnu.senseloop;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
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
import org.maplibre.android.MapLibre;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapLibreMapOptions;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.FeatureCollection;
import org.maplibre.geojson.Point;

import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.expressions.Expression.has;
import static org.maplibre.android.style.layers.Property.ICON_ANCHOR_LEFT;
import static org.maplibre.android.style.layers.PropertyFactory.circleColor;
import static org.maplibre.android.style.layers.PropertyFactory.circleRadius;
import static org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor;
import static org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth;
import static org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap;
import static org.maplibre.android.style.layers.PropertyFactory.iconAnchor;
import static org.maplibre.android.style.layers.PropertyFactory.iconImage;
import static org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement;
import static org.maplibre.android.style.layers.PropertyFactory.iconOffset;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import kr.ac.cbnu.senseloop.UiIntegrationContract.MissionItem;

/** Owns the map and foreground location subscription while the exploration map tab is visible. */
final class CampusMapPanel {
    static final int LOCATION_PERMISSION_REQUEST = 4721;
    private static final double MAX_ZOOM = 19.0;
    private static final double NAME_ZOOM = 17.0;
    private static final String STYLE_URL = "asset://gaesin/style.json";
    private static final String SENSOR_SOURCE = "sensors";
    private static final String SENSOR_PINS = "sensor-pins";
    private static final String SENSOR_LABELS = "sensor-labels";
    private static final String POSITION_SOURCE = "my-position";

    private final Activity activity;
    private final TextView sensorText;
    private final TextView availability;
    private final Button openMission;
    private final Consumer<MissionItem> open;
    private final Runnable refresh;
    private final Bitmap egg;
    private final Set<String> icons = new HashSet<>();
    private final Map<String, List<MissionItem>> groups = new LinkedHashMap<>();
    private final Map<MissionItem, Long> receivedAt = new LinkedHashMap<>();
    private final Runnable countdown = this::updateCooldowns;
    private String blockReason = "";
    private double renderedZoom = Double.NaN;
    private WoodDialog chooser;
    private final TextView status;
    private final Button fit;
    private final Button locate;
    private final Button zoomIn;
    private final Button zoomOut;
    private final Map<String, MissionItem> sensors = new LinkedHashMap<>();
    private MapView mapView;
    private MapLibreMap map;
    private LatLngBounds campus;
    private Style style;
    private GeoJsonSource sensorSource;
    private GeoJsonSource positionSource;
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

    CampusMapPanel(Activity activity, View panel, Consumer<MissionItem> open, Runnable refresh) {
        this.open = open;
        this.refresh = refresh;
        egg = BitmapFactory.decodeResource(activity.getResources(), R.drawable.egg_0);
        availability = panel.findViewById(R.id.txtCampusAvailability);
        openMission = panel.findViewById(R.id.btnCampusMission);
        openMission.setOnClickListener(v -> {
            MissionItem item = sensors.get(selectedSensor);
            if (canExplore(item)) open.accept(item);
        });
        this.activity = activity;
        sensorText = panel.findViewById(R.id.txtCampusSensor);
        status = panel.findViewById(R.id.txtCampusMapStatus);
        fit = panel.findViewById(R.id.btnFitCampus);
        locate = panel.findViewById(R.id.btnMapMyLocation);
        zoomIn = panel.findViewById(R.id.btnCampusZoomIn);
        zoomOut = panel.findViewById(R.id.btnCampusZoomOut);
        setControlsEnabled(false);
        fit.setOnClickListener(v -> fitCampus());
        locate.setOnClickListener(v -> requestMyLocation());
        zoomIn.setOnClickListener(v -> {
            if (map != null) map.animateCamera(CameraUpdateFactory.zoomIn());
        });
        zoomOut.setOnClickListener(v -> {
            if (map != null) map.animateCamera(CameraUpdateFactory.zoomOut());
        });
        panel.findViewById(R.id.txtCampusBoundaryCredit).setOnClickListener(v -> activity.startActivity(
                new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))));

        try {
            campus = new LatLngBounds.Builder().includes(readBoundary()).build();
        } catch (IOException | IllegalArgumentException invalidBoundary) {
            mapError = "캠퍼스 경계를 불러올 수 없어요.";
            updateText();
            return;
        }

        FrameLayout host = panel.findViewById(R.id.campusMapHost);
        MapLibre.getInstance(activity);
        mapView = new MapView(activity, MapLibreMapOptions.createFromAttributes(activity)
                .camera(new CameraPosition.Builder().target(campus.getCenter()).zoom(15).build())
                .compassEnabled(false).logoEnabled(false).attributionEnabled(false).textureMode(true));
        host.addView(mapView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mapView.onCreate(null);
        mapView.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (style != null && (r - l != oldR - oldL || b - t != oldB - oldT)) {
                fitCampus();
                renderMarkers();
            }
        });
        mapView.addOnDidFailLoadingMapListener(error -> {
            if (mapView == null) return;
            mapError = "캠퍼스 지도를 불러올 수 없어요.";
            setControlsEnabled(false);
            stopLocation();
            updateText();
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

    private void onMapReady(MapLibreMap ready) {
        if (mapView == null) return;
        map = ready;
        map.setLatLngBoundsForCameraTarget(campus);
        map.setMaxZoomPreference(MAX_ZOOM);
        map.getUiSettings().setTiltGesturesEnabled(false);
        map.getUiSettings().setRotateGesturesEnabled(false);
        map.addOnMapClickListener(this::selectPin);
        map.addOnCameraIdleListener(() -> {
            if (map != null && map.getCameraPosition().zoom != renderedZoom) renderMarkers();
        });
        map.setStyle(new Style.Builder().fromUri(STYLE_URL), this::onStyleReady);
    }

    private void onStyleReady(Style ready) {
        if (mapView == null) return;
        style = ready;
        mapError = null;
        sensorSource = new GeoJsonSource(SENSOR_SOURCE);
        positionSource = new GeoJsonSource(POSITION_SOURCE);
        style.addSource(sensorSource);
        style.addSource(positionSource);
        style.addLayer(new SymbolLayer(SENSOR_PINS, SENSOR_SOURCE).withProperties(
                iconImage(get("pin")), iconAllowOverlap(true), iconIgnorePlacement(false)));
        SymbolLayer labels = new SymbolLayer(SENSOR_LABELS, SENSOR_SOURCE).withProperties(
                iconImage(get("label")), iconAnchor(ICON_ANCHOR_LEFT), iconOffset(new Float[]{22f, 0f}));
        labels.setFilter(has("label"));
        labels.setMinZoom((float) NAME_ZOOM);
        style.addLayer(labels);
        addLandmarks();
        style.addLayer(new CircleLayer("position-dot", POSITION_SOURCE).withProperties(
                circleColor(0xFF1D64C8), circleRadius(7f), circleStrokeColor(Color.WHITE), circleStrokeWidth(2f)));
        setControlsEnabled(true);
        fitCampus();
        renderMarkers();
        startLocation();
        updateText();
    }

    private void addLandmarks() {
        List<Feature> places = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                activity.getResources().openRawResource(R.raw.gaesin_landmarks), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] place = line.split(",", -1);
                if (place.length != 4) continue;
                Feature label = Feature.fromGeometry(Point.fromLngLat(
                        Double.parseDouble(place[1]), Double.parseDouble(place[0])));
                String key = "landmark:" + place[3];
                style.addImage(key, textImage(place[2], 0xFF59503F, 0xE6FFFAE8));
                label.addStringProperty("icon", key);
                places.add(label);
            }
        } catch (IOException | NumberFormatException invalidLabels) {
            // A label error must not prevent selecting sensors.
            return;
        }
        style.addSource(new GeoJsonSource("landmarks", FeatureCollection.fromFeatures(places)));
        SymbolLayer names = new SymbolLayer("landmark-names", "landmarks")
                .withProperties(iconImage(get("icon")));
        names.setMinZoom(15.5f);
        style.addLayer(names);
    }

    private void setControlsEnabled(boolean enabled) {
        fit.setEnabled(enabled);
        locate.setEnabled(enabled);
        zoomIn.setEnabled(enabled);
        zoomOut.setEnabled(enabled);
    }

    private void fitCampus() {
        if (map == null || mapView.getWidth() <= 0 || mapView.getHeight() <= 0) return;
        int pad = Math.min(dp(18), Math.min(mapView.getWidth(), mapView.getHeight()) / 8);
        map.setMinZoomPreference(0);
        CameraPosition camera = map.getCameraForLatLngBounds(campus, new int[]{pad, pad, pad, pad});
        if (camera == null) {
            map.setMinZoomPreference(map.getCameraPosition().zoom);
            return;
        }
        map.moveCamera(CameraUpdateFactory.newCameraPosition(camera));
        map.setMinZoomPreference(Math.min(camera.zoom, MAX_ZOOM));
    }

    void setMissions(List<MissionItem> recommended,
                     List<MissionItem> manual, boolean loadFailed, String blockReason) {
        this.blockReason = blockReason;
        sensors.clear();
        // A sensor can be listed in both tabs. Keep the recommended item and its list ID.
        addMissions(manual);
        addMissions(recommended);
        receivedAt.keySet().retainAll(sensors.values());
        if (recommended != null && manual != null && !sensors.containsKey(selectedSensor)) selectedSensor = null;
        if (loadFailed) {
            sensorStatus = sensors.isEmpty() ? "탐험 장소를 불러오지 못했어요. 지도 탭을 다시 눌러 주세요."
                    : "일부 탐험 장소를 불러오지 못했어요. 지도 탭을 다시 눌러 주세요.";
        } else if (recommended == null || manual == null) {
            sensorStatus = "탐험 장소를 불러오는 중이에요.";
        } else {
            sensorStatus = sensors.isEmpty() ? "지도에 표시할 탐험 장소가 없어요." : "";
        }
        renderMarkers();
        updateCooldowns();
    }

    private void addMissions(List<MissionItem> missions) {
        if (missions == null) return;
        for (MissionItem sensor : missions) {
            if (sensor.latitude == null || sensor.longitude == null
                    || !(Math.abs(sensor.latitude) <= 90 && Math.abs(sensor.longitude) <= 180)) continue;
            sensors.put(sensor.sensorId, sensor);
            if (sensor.cooldownRemainingMs > 0) receivedAt.putIfAbsent(sensor, SystemClock.elapsedRealtime());
        }
    }

    private boolean canExplore(MissionItem item) {
        return blockReason.isEmpty() && mapError == null && UiMissionPolicy.canSelect(item);
    }

    private long remaining(MissionItem item) {
        long now = SystemClock.elapsedRealtime();
        return CampusPins.remainingMs(item, receivedAt.getOrDefault(item, now), now);
    }

    private void updateCooldowns() {
        sensorText.removeCallbacks(countdown);
        updateText();
        if (!resumed || receivedAt.isEmpty()) return;
        long delay = 60_000;
        for (MissionItem item : receivedAt.keySet()) {
            long left = remaining(item);
            if (left == 0) {
                // A timer can trigger a refresh. Only the server can enable the mission again.
                refresh.run();
                return;
            }
            delay = Math.min(delay, (left - 1) % 60_000 + 1);
        }
        sensorText.postDelayed(countdown, delay);
    }

    private void renderMarkers() {
        if (sensorSource == null || mapView.getWidth() == 0 || mapView.getHeight() == 0) return;
        renderedZoom = map.getCameraPosition().zoom;
        List<CampusPins.Group> points = new ArrayList<>();
        for (MissionItem item : sensors.values()) {
            PointF pixel = map.getProjection().toScreenLocation(new LatLng(item.latitude, item.longitude));
            points.add(new CampusPins.Group(item, pixel.x, pixel.y));
        }
        CampusPins.combineOverlaps(points, dp(40));
        groups.clear();
        List<Feature> features = new ArrayList<>();
        for (CampusPins.Group group : points) {
            MissionItem item = group.items.get(0);
            boolean multiple = group.items.size() > 1;
            boolean selected = group.items.contains(sensors.get(selectedSensor));
            boolean available = group.items.stream().anyMatch(this::canExplore);
            boolean recommended = available && group.items.stream().anyMatch(CampusPins::recommended);
            String text = multiple ? group.items.size() + "곳" : item.sensorId.replaceFirst("^sensor ", "");
            int color = selected ? 0xFF96561C : 0xFF346957;
            if (!available) color = 0xFF616773;
            String pin = "pin:" + text + ":" + color + ":" + recommended + ":" + selected;
            if (icons.add(pin)) style.addImage(pin, pinImage(text, color, recommended, selected));
            LatLng location = multiple
                    ? map.getProjection().fromScreenLocation(new PointF((float) group.x, (float) group.y))
                    : new LatLng(item.latitude, item.longitude);
            Feature point = Feature.fromGeometry(Point.fromLngLat(location.getLongitude(), location.getLatitude()));
            groups.put(item.sensorId, group.items);
            point.addStringProperty("id", item.sensorId);
            point.addStringProperty("pin", pin);
            if (!multiple && !item.sensorId.equals(item.locationName)) {
                String key = "label:" + item.locationName;
                if (icons.add(key)) style.addImage(key, textImage(MainActivity.placeName(item.locationName),
                        0xFF253D37, Color.WHITE));
                point.addStringProperty("label", key);
            }
            features.add(point);
        }
        sensorSource.setGeoJson(FeatureCollection.fromFeatures(features));
    }

    private Bitmap pinImage(String text, int color, boolean recommended, boolean selected) {
        Bitmap image = newImage(40, 40);
        Canvas canvas = scaledCanvas(image);
        Paint paint = labelPaint(text.length() > 2 ? 11 : 13);
        paint.setColor(selected ? 0xFF492A18 : Color.WHITE);
        canvas.drawCircle(20, 20, 18, paint);
        paint.setColor(recommended ? 0xFFFFCF52 : Color.WHITE);
        canvas.drawCircle(20, 20, 16.5f, paint);
        paint.setColor(color);
        canvas.drawCircle(20, 20, recommended ? 13.5f : 15, paint);
        paint.setColor(Color.WHITE);
        canvas.drawText(text, 20, 20 - (paint.ascent() + paint.descent()) / 2f, paint);
        if (recommended) {
            paint.setFilterBitmap(true);
            canvas.drawBitmap(egg, null, new RectF(24, 0, 40, 16), paint);
        }
        return image;
    }

    private Bitmap textImage(String text, int color, int background) {
        Paint paint = labelPaint(12);
        int width = (int) Math.ceil(paint.measureText(text)) + 12;
        Bitmap image = newImage(width, 22);
        Canvas canvas = scaledCanvas(image);
        paint.setColor(background);
        canvas.drawRoundRect(0, 0, width, 22, 5f, 5f, paint);
        paint.setColor(color);
        canvas.drawText(text, width / 2f, 11 - (paint.ascent() + paint.descent()) / 2f, paint);
        return image;
    }

    private Paint labelPaint(float size) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        paint.setTextSize(size);
        paint.setTextAlign(Paint.Align.CENTER);
        return paint;
    }

    private Bitmap newImage(int width, int height) {
        Bitmap image = Bitmap.createBitmap(dp(width), dp(height), Bitmap.Config.ARGB_8888);
        image.setDensity(activity.getResources().getDisplayMetrics().densityDpi);
        return image;
    }

    private Canvas scaledCanvas(Bitmap image) {
        Canvas canvas = new Canvas(image);
        float density = activity.getResources().getDisplayMetrics().density;
        canvas.scale(density, density);
        return canvas;
    }

    private int dp(float pixels) {
        return Math.round(pixels * activity.getResources().getDisplayMetrics().density);
    }

    private boolean selectPin(LatLng position) {
        PointF point = map.getProjection().toScreenLocation(position);
        int radius = dp(6);
        List<Feature> hits = map.queryRenderedFeatures(
                new RectF(point.x - radius, point.y - radius, point.x + radius, point.y + radius),
                SENSOR_PINS, SENSOR_LABELS);
        Set<MissionItem> choices = new LinkedHashSet<>();
        for (Feature feature : hits) {
            List<MissionItem> members = groups.get(feature.getStringProperty("id"));
            if (members != null) choices.addAll(members);
        }
        if (choices.isEmpty()) return false;
        if (choices.size() == 1) {
            select(choices.iterator().next().sensorId, false);
        } else {
            chooser = WoodDialog.with(activity).title("탐험 장소 선택");
            for (MissionItem item : choices) {
                chooser.choice(placeLabel(item) + "\n" + availabilityLabel(item),
                        () -> select(item.sensorId, true));
            }
            chooser.onDismiss(() -> chooser = null).show();
        }
        return true;
    }

    private void select(String id, boolean zoomToPin) {
        MissionItem item = sensors.get(id);
        if (item == null || map == null) return;
        selectedSensor = id;
        if (zoomToPin) {
            double zoom = Math.min(MAX_ZOOM, Math.max(NAME_ZOOM, map.getCameraPosition().zoom + 1));
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(item.latitude, item.longitude), zoom));
        }
        renderMarkers();
        updateText();
    }

    private String placeLabel(MissionItem item) {
        String number = item.sensorId.replaceFirst("^sensor ", "센서 ");
        if (item.sensorId.equals(item.locationName)) return number;
        return number + " · " + MainActivity.placeName(item.locationName);
    }

    private String availabilityLabel(MissionItem item) {
        if (item.cooldownRemainingMs > 0) {
            long left = remaining(item);
            return left > 0 ? 1 + (left - 1) / 60_000 + "분 후 탐험 가능" : "다시 확인 중";
        }
        if (!UiMissionPolicy.canSelect(item)) return MainActivity.missionAvailability(item);
        if (!blockReason.isEmpty()) return "지금은 탐험할 수 없어요";
        if (!CampusPins.recommended(item)) return "직접 고르기";
        return item.recommendationScore == null ? "추천 장소" : "추천 " + item.recommendationScore + "점";
    }

    private void updateText() {
        MissionItem picked = sensors.get(selectedSensor);
        sensorText.setText(picked == null ? "핀을 눌러 탐험 장소를 골라요." : placeLabel(picked));
        openMission.setVisibility(canExplore(picked) ? View.VISIBLE : View.GONE);
        String detail = picked == null ? "금색 테두리 · 추천     회색 · 탐험 대기" : availabilityLabel(picked);
        if (picked != null && myLocation != null) {
            float[] meters = new float[1];
            Location.distanceBetween(myLocation.getLatitude(), myLocation.getLongitude(),
                    picked.latitude, picked.longitude, meters);
            detail = "직선 약 " + Math.round(meters[0]) + "m · " + detail;
        }
        availability.setText(detail);
        String message = blockReason.isEmpty() ? sensorStatus : blockReason;
        status.setText(mapError != null ? mapError : (message + "\n" + locationStatus).trim());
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
        if (!resumed || positionSource == null || mapError != null || locationCallback != null) return;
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
        positionSource.setGeoJson(Point.fromLngLat(position.getLongitude(), position.getLatitude()));
        boolean withinView = campus.contains(position);
        locationStatus = withinView ? "" : "현재 위치가 캠퍼스 지도 범위 밖이에요.";
        if (centerOnLocation && withinView) map.animateCamera(CameraUpdateFactory.newLatLng(position));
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
        if (positionSource != null) positionSource.setGeoJson(FeatureCollection.fromFeatures(Collections.emptyList()));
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
            updateCooldowns();
        }
    }

    void pause() {
        if (resumed) {
            resumed = false;
            sensorText.removeCallbacks(countdown);
            stopLocation();
            mapView.onPause();
        }
    }

    void stop() {
        if (chooser != null) chooser.dismiss();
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
            MapView previous = mapView;
            mapView = null;
            map = null;
            style = null;
            sensorSource = null;
            positionSource = null;
            previous.onDestroy();
        }
    }
}
