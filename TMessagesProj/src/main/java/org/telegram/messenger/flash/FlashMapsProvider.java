package org.telegram.messenger.flash;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.RectF;
import android.location.Location;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Scroller;

import androidx.core.util.Consumer;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.IMapsProvider;
import org.telegram.messenger.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keyless map tiles behind the ORIGINAL map screens.
 *
 * Root cause of the blank Location tab (2026-12-22 screenshot): the
 * build ships no com.google.android.geo.API_KEY meta-data, so the
 * Google Maps SDK renders its logo and the centre pin but every tile
 * request is rejected -- a permanently blank beige map. There is no
 * server-side fix for that; it needs a Google Cloud key with billing.
 *
 * This provider implements the same IMapsProvider contract the
 * original screens already use (ChatAttachAlertLocationLayout,
 * LocationActivity, live-location cells) with OpenStreetMap raster
 * tiles: cached in memory and on disk, so re-opening the tab paints
 * instantly (cached-first) and only missing tiles fetch. No screen,
 * layout or design changes: same pin, same buttons, same cells --
 * only the tile source underneath changes. Satellite/hybrid have no
 * keyless source here and fall back to the standard layer.
 *
 * Tile usage follows the OSM tile policy: identifying User-Agent,
 * on-disk cache, and the "© OpenStreetMap contributors" attribution
 * drawn on the map.
 */
public class FlashMapsProvider implements IMapsProvider {

    private static final String TILE_URL =
            "https://tile.openstreetmap.org/%d/%d/%d.png";
    private static final String USER_AGENT =
            "FlashMessenger/1.0 (org.flash.messenger; own-server client)";
    private static final int TILE_SIZE = 256;
    private static final float MIN_ZOOM = 2f;
    private static final float MAX_ZOOM = 19f;

    private static final ConcurrentHashMap<String, Bitmap> memoryCache =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> inFlight =
            new ConcurrentHashMap<>();
    private static final ExecutorService tilePool =
            Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "flash-map-tiles");
                thread.setDaemon(true);
                return thread;
            });
    private static volatile File cacheDir;

    @Override
    public void initializeMaps(Context context) {
        ensureCacheDir(context);
    }

    @Override
    public IMapView onCreateMapView(Context context) {
        ensureCacheDir(context);
        return new OsmMapView(context);
    }

    @Override
    public IMarkerOptions onCreateMarkerOptions() {
        return new MarkerOptionsImpl();
    }

    @Override
    public ICircleOptions onCreateCircleOptions() {
        return new CircleOptionsImpl();
    }

    @Override
    public ILatLngBoundsBuilder onCreateLatLngBoundsBuilder() {
        return new BoundsBuilderImpl();
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLng(LatLng latLng) {
        return new CameraUpdateImpl(latLng, -1f, null, 0);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngZoom(LatLng latLng, float zoom) {
        return new CameraUpdateImpl(latLng, zoom, null, 0);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngBounds(ILatLngBounds bounds, int padding) {
        return new CameraUpdateImpl(null, -1f, (BoundsImpl) bounds, padding);
    }

    @Override
    public IMapStyleOptions loadRawResourceStyle(Context context, int resId) {
        // Night styling is a Google-Maps JSON style; OSM tiles have no
        // equivalent here, so the standard layer is shown as-is.
        return new IMapStyleOptions() {};
    }

    @Override
    public String getMapsAppPackageName() {
        return "com.google.android.apps.maps";
    }

    @Override
    public int getInstallMapsString() {
        return R.string.InstallGoogleMaps;
    }

    private static void ensureCacheDir(Context context) {
        if (cacheDir != null) return;
        try {
            Context app = context != null ? context.getApplicationContext()
                    : ApplicationLoader.applicationContext;
            if (app == null) return;
            File dir = new File(app.getCacheDir(), "flash-map-tiles");
            if (!dir.exists()) dir.mkdirs();
            cacheDir = dir;
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // ---------- Web-Mercator helpers ----------

    static double worldX(double longitude, float zoom) {
        double scale = TILE_SIZE * Math.pow(2, zoom);
        return (longitude + 180.0) / 360.0 * scale;
    }

    static double worldY(double latitude, float zoom) {
        double scale = TILE_SIZE * Math.pow(2, zoom);
        double sin = Math.sin(Math.toRadians(
                Math.max(-85.05112878, Math.min(85.05112878, latitude))));
        return (0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI)) * scale;
    }

    static double longitudeOf(double worldX, float zoom) {
        double scale = TILE_SIZE * Math.pow(2, zoom);
        return worldX / scale * 360.0 - 180.0;
    }

    static double latitudeOf(double worldY, float zoom) {
        double scale = TILE_SIZE * Math.pow(2, zoom);
        double n = Math.PI - 2 * Math.PI * worldY / scale;
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }

    private static final class CameraUpdateImpl implements ICameraUpdate {
        final LatLng target;
        final float zoom;
        final BoundsImpl bounds;
        final int padding;

        CameraUpdateImpl(LatLng target, float zoom, BoundsImpl bounds, int padding) {
            this.target = target;
            this.zoom = zoom;
            this.bounds = bounds;
            this.padding = padding;
        }
    }

    private static final class BoundsImpl implements ILatLngBounds {
        double minLat = 90, maxLat = -90, minLng = 180, maxLng = -180;
        boolean empty = true;

        @Override
        public LatLng getCenter() {
            if (empty) return new LatLng(0, 0);
            return new LatLng((minLat + maxLat) / 2, (minLng + maxLng) / 2);
        }
    }

    private static final class BoundsBuilderImpl implements ILatLngBoundsBuilder {
        private final BoundsImpl bounds = new BoundsImpl();

        @Override
        public ILatLngBoundsBuilder include(LatLng latLng) {
            if (latLng != null) {
                bounds.empty = false;
                bounds.minLat = Math.min(bounds.minLat, latLng.latitude);
                bounds.maxLat = Math.max(bounds.maxLat, latLng.latitude);
                bounds.minLng = Math.min(bounds.minLng, latLng.longitude);
                bounds.maxLng = Math.max(bounds.maxLng, latLng.longitude);
            }
            return this;
        }

        @Override
        public ILatLngBounds build() {
            return bounds;
        }
    }

    private static final class MarkerOptionsImpl implements IMarkerOptions {
        LatLng position;
        Bitmap iconBitmap;
        int iconResId;
        float anchorU = 0.5f, anchorV = 1f;

        @Override public IMarkerOptions position(LatLng latLng) { position = latLng; return this; }
        @Override public IMarkerOptions icon(Bitmap bitmap) { iconBitmap = bitmap; return this; }
        @Override public IMarkerOptions icon(int resId) { iconResId = resId; return this; }
        @Override public IMarkerOptions anchor(float u, float v) { anchorU = u; anchorV = v; return this; }
        @Override public IMarkerOptions title(String title) { return this; }
        @Override public IMarkerOptions snippet(String snippet) { return this; }
        @Override public IMarkerOptions flat(boolean flat) { return this; }
    }

    private static final class CircleOptionsImpl implements ICircleOptions {
        LatLng center;
        double radius;
        int strokeColor = Color.BLUE;
        int fillColor = 0x220000FF;
        int strokeWidth = 2;

        @Override public ICircleOptions center(LatLng latLng) { center = latLng; return this; }
        @Override public ICircleOptions radius(double r) { radius = r; return this; }
        @Override public ICircleOptions strokeColor(int color) { strokeColor = color; return this; }
        @Override public ICircleOptions fillColor(int color) { fillColor = color; return this; }
        @Override public ICircleOptions strokePattern(List<PatternItem> patternItems) { return this; }
        @Override public ICircleOptions strokeWidth(int width) { strokeWidth = width; return this; }
    }

    // ---------- map view ----------

    private final class OsmMapView extends View implements IMapView, IMap {
        private double centerLat = 30.0444; // Cairo until a camera update lands
        private double centerLng = 31.2357;
        private float zoom = 13f;
        private int padLeft, padTop, padRight, padBottom;
        private boolean myLocationEnabled;
        private Location myLocation;
        private Runnable cameraIdleListener;
        private Runnable cameraMoveListener;
        private Runnable mapLoadedListener;
        private OnCameraMoveStartedListener moveStartedListener;
        private OnMarkerClickListener markerClickListener;
        private Consumer<Location> myLocationListener;
        private ITouchInterceptor dispatchInterceptor;
        private ITouchInterceptor interceptInterceptor;
        private Runnable layoutListener;
        private boolean loadedFired;
        private final ArrayList<MarkerImpl> markers = new ArrayList<>();
        private final ArrayList<CircleImpl> circles = new ArrayList<>();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Scroller scroller;
        private final GestureDetector gestureDetector;
        private final ScaleGestureDetector scaleDetector;
        private boolean scaling;
        private float lastTouchX, lastTouchY;
        private boolean touching;
        private int lastFlingX, lastFlingY;

        OsmMapView(Context context) {
            super(context);
            setBackgroundColor(0xFFE8E4D8);
            textPaint.setColor(0xAA000000);
            textPaint.setTextSize(28f);
            scroller = new Scroller(context);
            gestureDetector = new GestureDetector(context,
                    new GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public boolean onDown(MotionEvent e) {
                            scroller.forceFinished(true);
                            return true;
                        }

                        @Override
                        public boolean onScroll(MotionEvent e1, MotionEvent e2,
                                                float distanceX, float distanceY) {
                            if (scaling) return true;
                            notifyMoveStarted(
                                    OnCameraMoveStartedListener.REASON_GESTURE);
                            panBy(distanceX, distanceY);
                            return true;
                        }

                        @Override
                        public boolean onFling(MotionEvent e1, MotionEvent e2,
                                               float velocityX, float velocityY) {
                            lastFlingX = 0;
                            lastFlingY = 0;
                            scroller.fling(0, 0, (int) -velocityX,
                                    (int) -velocityY, -100000, 100000,
                                    -100000, 100000);
                            invalidate();
                            return true;
                        }

                        @Override
                        public boolean onDoubleTap(MotionEvent e) {
                            zoomAt(e.getX(), e.getY(),
                                    Math.min(MAX_ZOOM, zoom + 1f));
                            notifyCameraIdle();
                            return true;
                        }

                        @Override
                        public boolean onSingleTapUp(MotionEvent e) {
                            if (markerClickListener != null) {
                                for (int i = markers.size() - 1; i >= 0; i--) {
                                    MarkerImpl marker = markers.get(i);
                                    Point point = screenPoint(marker.position);
                                    if (Math.abs(e.getX() - point.x) < 72
                                            && Math.abs(e.getY() - point.y) < 72) {
                                        return markerClickListener.onClick(marker);
                                    }
                                }
                            }
                            return true;
                        }
                    });
            scaleDetector = new ScaleGestureDetector(context,
                    new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        @Override
                        public boolean onScaleBegin(ScaleGestureDetector detector) {
                            scaling = true;
                            notifyMoveStarted(
                                    OnCameraMoveStartedListener.REASON_GESTURE);
                            return true;
                        }

                        @Override
                        public boolean onScale(ScaleGestureDetector detector) {
                            float newZoom = clampZoom(zoom + (float)
                                    (Math.log(detector.getScaleFactor())
                                            / Math.log(2)));
                            zoomAt(detector.getFocusX(), detector.getFocusY(),
                                    newZoom);
                            return true;
                        }

                        @Override
                        public void onScaleEnd(ScaleGestureDetector detector) {
                            scaling = false;
                            notifyCameraIdle();
                        }
                    });
        }

        private float clampZoom(float value) {
            return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, value));
        }

        private void notifyMoveStarted(int reason) {
            if (moveStartedListener != null) {
                try { moveStartedListener.onCameraMoveStarted(reason); }
                catch (Exception e) { FileLog.e(e); }
            }
        }

        private void notifyCameraIdle() {
            if (cameraIdleListener != null) {
                try { cameraIdleListener.run(); }
                catch (Exception e) { FileLog.e(e); }
            }
        }

        private void notifyCameraMove() {
            if (cameraMoveListener != null) {
                try { cameraMoveListener.run(); }
                catch (Exception e) { FileLog.e(e); }
            }
            invalidate();
        }

        private void panBy(float dx, float dy) {
            double cx = worldX(centerLng, zoom) + dx;
            double cy = worldY(centerLat, zoom) + dy;
            centerLng = longitudeOf(cx, zoom);
            centerLat = latitudeOf(cy, zoom);
            notifyCameraMove();
        }

        private void zoomAt(float focusX, float focusY, float newZoom) {
            if (newZoom == zoom) return;
            double anchorLng = longitudeOf(worldX(centerLng, zoom)
                    + focusX - getWidth() / 2.0, zoom);
            double anchorLat = latitudeOf(worldY(centerLat, zoom)
                    + focusY - getHeight() / 2.0, zoom);
            zoom = newZoom;
            centerLng = longitudeOf(worldX(anchorLng, zoom)
                    - (focusX - getWidth() / 2.0), zoom);
            centerLat = latitudeOf(worldY(anchorLat, zoom)
                    - (focusY - getHeight() / 2.0), zoom);
            notifyCameraMove();
        }

        private Point screenPoint(LatLng latLng) {
            if (latLng == null) return new Point(0, 0);
            double x = worldX(latLng.longitude, zoom)
                    - worldX(centerLng, zoom) + getWidth() / 2.0;
            double y = worldY(latLng.latitude, zoom)
                    - worldY(centerLat, zoom) + getHeight() / 2.0;
            return new Point((int) Math.round(x), (int) Math.round(y));
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (dispatchInterceptor != null) {
                try {
                    return dispatchInterceptor.onInterceptTouchEvent(event,
                            ev -> superDispatchTouchEvent(ev));
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            return superDispatchTouchEvent(event);
        }

        private boolean superDispatchTouchEvent(MotionEvent event) {
            return super.dispatchTouchEvent(event);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (interceptInterceptor != null) {
                try {
                    Boolean handled = interceptInterceptor
                            .onInterceptTouchEvent(event,
                                    ev -> handleTouch(ev));
                    if (handled != null) return handled;
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            return handleTouch(event);
        }

        private boolean handleTouch(MotionEvent event) {
            boolean result = scaleDetector.onTouchEvent(event);
            result = gestureDetector.onTouchEvent(event) || result;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                if (touching && !scaling && scroller.isFinished()) {
                    notifyCameraIdle();
                }
                touching = false;
            } else if (action == MotionEvent.ACTION_DOWN) {
                touching = true;
                lastTouchX = event.getX();
                lastTouchY = event.getY();
            }
            return true;
        }

        @Override
        public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                int dx = scroller.getCurrX() - lastFlingX;
                int dy = scroller.getCurrY() - lastFlingY;
                lastFlingX = scroller.getCurrX();
                lastFlingY = scroller.getCurrY();
                if (dx != 0 || dy != 0) panBy(dx, dy);
                if (scroller.isFinished()) notifyCameraIdle();
                invalidate();
            }
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (layoutListener != null) {
                try { layoutListener.run(); } catch (Exception e) { FileLog.e(e); }
            }
            if (!loadedFired && getWidth() > 0 && getHeight() > 0) {
                loadedFired = true;
                if (mapLoadedListener != null) {
                    post(() -> {
                        try { mapLoadedListener.run(); }
                        catch (Exception e) { FileLog.e(e); }
                    });
                }
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int width = getWidth();
            int height = getHeight();
            if (width <= 0 || height <= 0) return;
            int tileZoom = Math.max(0, Math.min(19, Math.round(zoom)));
            double scaleFactor = Math.pow(2, zoom - tileZoom);
            double centerWorldX = worldX(centerLng, tileZoom);
            double centerWorldY = worldY(centerLat, tileZoom);
            double tileScreen = TILE_SIZE * scaleFactor;
            int tilesAcross = 1 << tileZoom;
            double leftWorld = centerWorldX - width / 2.0 / scaleFactor;
            double topWorld = centerWorldY - height / 2.0 / scaleFactor;
            int firstTileX = (int) Math.floor(leftWorld / TILE_SIZE);
            int firstTileY = (int) Math.floor(topWorld / TILE_SIZE);
            int countX = (int) Math.ceil(width / tileScreen) + 2;
            int countY = (int) Math.ceil(height / tileScreen) + 2;
            paint.setFilterBitmap(true);
            for (int i = 0; i < countX; i++) {
                for (int j = 0; j < countY; j++) {
                    int tileX = firstTileX + i;
                    int tileY = firstTileY + j;
                    if (tileY < 0 || tileY >= tilesAcross) continue;
                    int wrappedX = ((tileX % tilesAcross) + tilesAcross)
                            % tilesAcross;
                    float left = (float) ((tileX * TILE_SIZE - leftWorld)
                            * scaleFactor);
                    float top = (float) ((tileY * TILE_SIZE - topWorld)
                            * scaleFactor);
                    Bitmap tile = tile(tileZoom, wrappedX, tileY);
                    if (tile != null) {
                        canvas.drawBitmap(tile, null, new RectF(left, top,
                                left + (float) tileScreen + 1,
                                top + (float) tileScreen + 1), paint);
                    }
                }
            }
            // Circles (accuracy / proximity radius).
            for (CircleImpl circle : circles) {
                if (circle.center == null || circle.radius <= 0) continue;
                Point point = screenPoint(circle.center);
                double metersPerPixel = 156543.03392
                        * Math.cos(Math.toRadians(circle.center.latitude))
                        / Math.pow(2, zoom);
                float radiusPx = (float) (circle.radius / metersPerPixel);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(circle.fillColor);
                canvas.drawCircle(point.x, point.y, radiusPx, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, circle.strokeWidth));
                paint.setColor(circle.strokeColor);
                canvas.drawCircle(point.x, point.y, radiusPx, paint);
            }
            // My-location dot.
            if (myLocationEnabled && myLocation != null) {
                Point point = screenPoint(new LatLng(myLocation.getLatitude(),
                        myLocation.getLongitude()));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFF4285F4);
                canvas.drawCircle(point.x, point.y, 18f, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(6f);
                paint.setColor(Color.WHITE);
                canvas.drawCircle(point.x, point.y, 18f, paint);
            }
            // Markers.
            for (MarkerImpl marker : markers) {
                if (marker.position == null) continue;
                Point point = screenPoint(marker.position);
                Bitmap icon = marker.iconBitmap;
                if (icon == null && marker.iconResId != 0) {
                    try {
                        icon = BitmapFactory.decodeResource(getResources(),
                                marker.iconResId);
                        marker.iconBitmap = icon;
                    } catch (Exception ignored) {}
                }
                if (icon != null) {
                    canvas.save();
                    canvas.rotate(marker.rotation, point.x, point.y);
                    canvas.drawBitmap(icon,
                            point.x - icon.getWidth() * marker.anchorU,
                            point.y - icon.getHeight() * marker.anchorV,
                            paint);
                    canvas.restore();
                } else {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(0xFFEA4335);
                    canvas.drawCircle(point.x, point.y - 24, 24f, paint);
                    paint.setColor(Color.WHITE);
                    canvas.drawCircle(point.x, point.y - 24, 10f, paint);
                }
            }
            // OSM attribution (tile policy).
            String attribution = "© OpenStreetMap contributors";
            float textWidth = textPaint.measureText(attribution);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x99FFFFFF);
            canvas.drawRect(width - textWidth - 16, height - 44,
                    width, height, paint);
            canvas.drawText(attribution, width - textWidth - 8,
                    height - 14, textPaint);
        }

        private Bitmap tile(int tileZoom, int tileX, int tileY) {
            String key = tileZoom + "/" + tileX + "/" + tileY;
            Bitmap cached = memoryCache.get(key);
            if (cached != null) return cached;
            if (inFlight.putIfAbsent(key, Boolean.TRUE) == null) {
                tilePool.execute(() -> {
                    try {
                        Bitmap bitmap = loadTile(key, tileZoom, tileX, tileY);
                        if (bitmap != null) {
                            if (memoryCache.size() > 512) memoryCache.clear();
                            memoryCache.put(key, bitmap);
                            postInvalidate();
                        }
                    } finally {
                        inFlight.remove(key);
                    }
                });
            }
            return null;
        }

        private Bitmap loadTile(String key, int tileZoom, int tileX, int tileY) {
            File file = cacheDir == null ? null
                    : new File(cacheDir, key.replace('/', '_') + ".png");
            if (file != null && file.exists() && file.length() > 0) {
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
                if (bitmap != null) return bitmap;
            }
            HttpURLConnection connection = null;
            try {
                URL url = new URL(String.format(Locale.US, TILE_URL,
                        tileZoom, tileX, tileY));
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestProperty("User-Agent", USER_AGENT);
                connection.setConnectTimeout(6000);
                connection.setReadTimeout(6000);
                try (InputStream input = connection.getInputStream()) {
                    byte[] bytes = readAll(input);
                    if (bytes.length == 0) return null;
                    if (file != null) {
                        try (FileOutputStream output =
                                     new FileOutputStream(file)) {
                            output.write(bytes);
                        } catch (Exception ignored) {}
                    }
                    return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                }
            } catch (Exception e) {
                FileLog.d("FlashMaps tile " + key + " failed: " + e);
                return null;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }

        private byte[] readAll(InputStream input) throws Exception {
            java.io.ByteArrayOutputStream output =
                    new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) {
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }

        // IMapView
        @Override public View getView() { return this; }

        @Override
        public void getMapAsync(Consumer<IMap> callback) {
            // Instant: no SDK init round-trip, tiles paint cached-first.
            post(() -> callback.accept(this));
        }

        @Override public void onResume() { invalidate(); }
        @Override public void onPause() {}
        @Override public void onCreate(Bundle savedInstance) {}
        @Override public void onDestroy() {
            markers.clear();
            circles.clear();
            setMyLocationEnabled(false);
        }
        @Override public void onLowMemory() { memoryCache.clear(); }

        @Override
        public void setOnDispatchTouchEventInterceptor(ITouchInterceptor interceptor) {
            dispatchInterceptor = interceptor;
        }

        @Override
        public void setOnInterceptTouchEventInterceptor(ITouchInterceptor interceptor) {
            interceptInterceptor = interceptor;
        }

        @Override
        public void setOnLayoutListener(Runnable callback) {
            layoutListener = callback;
        }

        // IMap
        @Override
        public void setMapType(int mapType) {
            // Standard layer for every type (no keyless satellite here).
            invalidate();
        }

        private void applyCameraUpdate(ICameraUpdate update) {
            if (!(update instanceof CameraUpdateImpl)) return;
            CameraUpdateImpl camera = (CameraUpdateImpl) update;
            if (camera.bounds != null && !camera.bounds.empty) {
                LatLng center = camera.bounds.getCenter();
                centerLat = center.latitude;
                centerLng = center.longitude;
                if (getWidth() > 0 && getHeight() > 0) {
                    double lngSpan = Math.max(0.0001,
                            camera.bounds.maxLng - camera.bounds.minLng);
                    double latSpan = Math.max(0.0001,
                            camera.bounds.maxLat - camera.bounds.minLat);
                    double zoomX = Math.log(getWidth() * 360.0
                            / (TILE_SIZE * lngSpan)) / Math.log(2);
                    double zoomY = Math.log(getHeight() * 180.0
                            / (TILE_SIZE * latSpan)) / Math.log(2);
                    zoom = clampZoom((float) Math.min(zoomX, zoomY));
                }
            } else if (camera.target != null) {
                centerLat = camera.target.latitude;
                centerLng = camera.target.longitude;
                if (camera.zoom > 0) zoom = clampZoom(camera.zoom);
            }
            notifyCameraMove();
        }

        @Override
        public void animateCamera(ICameraUpdate update) {
            applyCameraUpdate(update);
            notifyCameraIdle();
        }

        @Override
        public void animateCamera(ICameraUpdate update,
                                  ICancelableCallback callback) {
            applyCameraUpdate(update);
            notifyCameraIdle();
            if (callback != null) callback.onFinish();
        }

        @Override
        public void animateCamera(ICameraUpdate update, int duration,
                                  ICancelableCallback callback) {
            animateCamera(update, callback);
        }

        @Override
        public void moveCamera(ICameraUpdate update) {
            applyCameraUpdate(update);
        }

        @Override public float getMaxZoomLevel() { return MAX_ZOOM; }
        @Override public float getMinZoomLevel() { return MIN_ZOOM; }

        private android.location.LocationListener locationListener;

        @Override
        public void setMyLocationEnabled(boolean enabled) {
            myLocationEnabled = enabled;
            try {
                android.location.LocationManager manager =
                        (android.location.LocationManager) getContext()
                                .getSystemService(Context.LOCATION_SERVICE);
                if (manager != null) {
                    if (enabled) {
                        if (locationListener == null) {
                            locationListener =
                                    new android.location.LocationListener() {
                                        @Override
                                        public void onLocationChanged(
                                                Location location) {
                                            setMyLocation(location);
                                        }
                                        @Override public void onStatusChanged(
                                                String provider, int status,
                                                Bundle extras) {}
                                        @Override public void onProviderEnabled(
                                                String provider) {}
                                        @Override public void onProviderDisabled(
                                                String provider) {}
                                    };
                        }
                        for (String provider : new String[]{
                                android.location.LocationManager.GPS_PROVIDER,
                                android.location.LocationManager.NETWORK_PROVIDER}) {
                            try {
                                Location last = manager
                                        .getLastKnownLocation(provider);
                                if (last != null) setMyLocation(last);
                                manager.requestLocationUpdates(provider,
                                        2000, 5, locationListener);
                            } catch (SecurityException ignored) {
                                // No location permission: original
                                // permission cell/state handles it;
                                // the map itself still renders.
                            }
                        }
                    } else if (locationListener != null) {
                        manager.removeUpdates(locationListener);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            invalidate();
        }

        @Override
        public IUISettings getUiSettings() {
            return new IUISettings() {
                @Override public void setZoomControlsEnabled(boolean e) {}
                @Override public void setMyLocationButtonEnabled(boolean e) {}
                @Override public void setCompassEnabled(boolean e) {}
            };
        }

        @Override
        public void setOnCameraIdleListener(Runnable callback) {
            cameraIdleListener = callback;
        }

        @Override
        public void setOnCameraMoveStartedListener(
                OnCameraMoveStartedListener listener) {
            moveStartedListener = listener;
        }

        @Override
        public CameraPosition getCameraPosition() {
            return new CameraPosition(new LatLng(centerLat, centerLng), zoom);
        }

        @Override
        public void setOnMapLoadedCallback(Runnable callback) {
            mapLoadedListener = callback;
            if (loadedFired && callback != null) {
                post(() -> {
                    try { callback.run(); } catch (Exception e) { FileLog.e(e); }
                });
            }
        }

        @Override
        public IProjection getProjection() {
            return latLng -> screenPoint(latLng);
        }

        @Override
        public void setPadding(int left, int top, int right, int bottom) {
            padLeft = left;
            padTop = top;
            padRight = right;
            padBottom = bottom;
        }

        @Override
        public void setMapStyle(IMapStyleOptions style) {}

        @Override
        public IMarker addMarker(IMarkerOptions markerOptions) {
            MarkerImpl marker = new MarkerImpl((MarkerOptionsImpl) markerOptions);
            markers.add(marker);
            invalidate();
            return marker;
        }

        @Override
        public void setOnMyLocationChangeListener(Consumer<Location> callback) {
            myLocationListener = callback;
        }

        /** Feed a fresh fix into the my-location dot/listener. */
        void setMyLocation(Location location) {
            myLocation = location;
            if (myLocationListener != null && location != null) {
                try { myLocationListener.accept(location); }
                catch (Exception e) { FileLog.e(e); }
            }
            invalidate();
        }

        @Override
        public void setOnMarkerClickListener(OnMarkerClickListener listener) {
            markerClickListener = listener;
        }

        @Override
        public void setOnCameraMoveListener(Runnable callback) {
            cameraMoveListener = callback;
        }

        @Override
        public ICircle addCircle(ICircleOptions circleOptions) {
            CircleImpl circle = new CircleImpl((CircleOptionsImpl) circleOptions);
            circles.add(circle);
            invalidate();
            return circle;
        }

        private final class MarkerImpl implements IMarker {
            LatLng position;
            Bitmap iconBitmap;
            int iconResId;
            float anchorU = 0.5f, anchorV = 1f;
            float rotation;
            Object tag;

            MarkerImpl(MarkerOptionsImpl options) {
                if (options != null) {
                    position = options.position;
                    iconBitmap = options.iconBitmap;
                    iconResId = options.iconResId;
                    anchorU = options.anchorU;
                    anchorV = options.anchorV;
                }
            }

            @Override public Object getTag() { return tag; }
            @Override public void setTag(Object value) { tag = value; }
            @Override public LatLng getPosition() { return position; }

            @Override
            public void setPosition(LatLng latLng) {
                position = latLng;
                invalidate();
            }

            @Override
            public void setRotation(float value) {
                rotation = value;
                invalidate();
            }

            @Override
            public void setIcon(Bitmap bitmap) {
                iconBitmap = bitmap;
                invalidate();
            }

            @Override
            public void setIcon(int resId) {
                iconResId = resId;
                iconBitmap = null;
                invalidate();
            }

            @Override
            public void remove() {
                markers.remove(this);
                invalidate();
            }
        }

        private final class CircleImpl implements ICircle {
            LatLng center;
            double radius;
            int strokeColor;
            int fillColor;
            int strokeWidth;

            CircleImpl(CircleOptionsImpl options) {
                if (options != null) {
                    center = options.center;
                    radius = options.radius;
                    strokeColor = options.strokeColor;
                    fillColor = options.fillColor;
                    strokeWidth = options.strokeWidth;
                }
            }

            @Override
            public void setStrokeColor(int color) {
                strokeColor = color;
                invalidate();
            }

            @Override
            public void setFillColor(int color) {
                fillColor = color;
                invalidate();
            }

            @Override
            public void setRadius(double value) {
                radius = value;
                invalidate();
            }

            @Override public double getRadius() { return radius; }

            @Override
            public void setCenter(LatLng latLng) {
                center = latLng;
                invalidate();
            }

            @Override
            public void remove() {
                circles.remove(this);
                invalidate();
            }
        }
    }
}
