package app.template.extension;

import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@SuppressWarnings("unused")
public final class QuickIptvSearchChecker {

    private static final String TAG = "QuickIptvMorphe";
    private static final int CONNECT_TIMEOUT_MS = 4500;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int RETRY_CONNECT_TIMEOUT_MS = 7000;
    private static final int RETRY_READ_TIMEOUT_MS = 7000;
    private static final int MAX_REDIRECTS = 6;
    private static final long RETRY_DELAY_MS = 350L;
    private static final long SEARCH_DEBOUNCE_MS = 550L;
    private static final String USER_AGENT = "QuickIPTVPlayer/1.0";

    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private static final Object STATE_LOCK = new Object();
    private static volatile String activeModeKey = "";
    private static final Set<String> queuedForGeneration = Collections.synchronizedSet(new HashSet<String>());
    private static ScheduledFuture<?> pendingSearchTask = null;

    private static final ScheduledExecutorService DEBOUNCER = Executors.newSingleThreadScheduledExecutor(
        new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "QuickIptvHealth-Debounce");
                t.setDaemon(true);
                return t;
            }
        }
    );

    private static final class BatchStats {
        final long startMs = SystemClock.elapsedRealtime();
        final AtomicInteger remaining;
        final AtomicInteger readyCount = new AtomicInteger(0);
        final AtomicInteger failedCount = new AtomicInteger(0);

        BatchStats(int total) {
            this.remaining = new AtomicInteger(total);
        }
    }

    // Single sequential worker prevents tripping IPTV 1-2 connection account limits.
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor(
        new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "QuickIptvHealth-Worker");
                t.setDaemon(true);
                return t;
            }
        }
    );

    private static volatile boolean bgScanLogged = false;
    private static volatile boolean playStoreBypassLogged = false;
    private static volatile boolean clearCacheOnNewPass = false;

    private QuickIptvSearchChecker() {
    }

    public static void logBackgroundScanBlocked() {
        clearCacheOnNewPass = true;
        if (!bgScanLogged) {
            bgScanLogged = true;
            Log.i(TAG, "Blocked full-playlist background scan (x30.f)");
        }
    }

    public static void logPlayStoreBypass() {
        if (!playStoreBypassLogged) {
            playStoreBypassLogged = true;
            Log.i(TAG, "Bypassed PairIP Play Store check (LicenseClient.checkLicense)");
        }
    }

    public static HashMap<Object, Object> clearPersistentStore(Object rj1Obj) {
        clearCacheOnNewPass = true;
        deleteStoreFiles(rj1Obj);
        Log.i(TAG, "Cleared persisted health store on startup (rj1.d)");
        return new HashMap<>();
    }

    public static void onSearchFiltered(Object d63Obj, String rawQuery, List<?> filteredChannels) {
        onSearchOrFavoritesFiltered(d63Obj, rawQuery, false, filteredChannels);
    }

    public static void onSearchOrFavoritesFiltered(
        Object d63Obj,
        String rawQuery,
        boolean favoritesOnly,
        List<?> filteredChannels
    ) {
        String query = rawQuery == null ? "" : rawQuery.trim();
        Object x30Obj = resolveHealthManager(d63Obj);
        if (x30Obj == null) {
            Log.w(TAG, "Could not resolve x30 from d63");
            return;
        }

        boolean active = favoritesOnly || !query.isEmpty();
        if (!active) {
            synchronized (STATE_LOCK) {
                if (pendingSearchTask != null) {
                    pendingSearchTask.cancel(false);
                    pendingSearchTask = null;
                }
                if (!activeModeKey.isEmpty()) {
                    long gen = GENERATION.incrementAndGet();
                    activeModeKey = "";
                    queuedForGeneration.clear();
                    Log.i(TAG, "Search/Favorites exited -> gen=" + gen + ", cancelling active checks");
                    if (clearCacheOnNewPass) {
                        clearAllHealthState(x30Obj, true);
                    } else {
                        clearCheckingSet(x30Obj);
                        triggerUiRefresh(x30Obj);
                    }
                }
            }
            return;
        }

        final String modeLabel = favoritesOnly ? "FAVORITES" : "SEARCH";
        String modeKey = (favoritesOnly ? "FAV:" : "SEARCH:") + query;
        final long gen;
        final List<String> urlsToCheck = new ArrayList<>();
        boolean isNewContext = false;

        synchronized (STATE_LOCK) {
            if (!modeKey.equals(activeModeKey)) {
                isNewContext = true;
                if (pendingSearchTask != null) {
                    pendingSearchTask.cancel(false);
                    pendingSearchTask = null;
                }
                gen = GENERATION.incrementAndGet();
                activeModeKey = modeKey;
                queuedForGeneration.clear();
                Log.i(TAG, "New " + modeLabel + " view query=\"" + query + "\" gen=" + gen
                    + " matchingRows=" + (filteredChannels == null ? 0 : filteredChannels.size()));
                if (clearCacheOnNewPass) {
                    clearAllHealthState(x30Obj, false);
                } else {
                    clearCheckingSet(x30Obj);
                }
            } else {
                gen = GENERATION.get();
            }

            if (filteredChannels != null && !filteredChannels.isEmpty()) {
                Set<String> uniqueUrls = new LinkedHashSet<>();
                for (Object item : filteredChannels) {
                    String url = extractStreamUrl(item);
                    if (url != null && !url.isEmpty()) {
                        uniqueUrls.add(url);
                    }
                }
                for (String url : uniqueUrls) {
                    if (queuedForGeneration.add(url)) {
                        urlsToCheck.add(url);
                    }
                }
            }

            if (urlsToCheck.isEmpty()) {
                if (isNewContext) {
                    triggerUiRefresh(x30Obj);
                }
                return;
            }

            if (favoritesOnly) {
                markChecking(x30Obj, urlsToCheck);
            } else {
                if (isNewContext) {
                    triggerUiRefresh(x30Obj);
                }
                Log.i(TAG, "Debouncing SEARCH checks for " + SEARCH_DEBOUNCE_MS + "ms ("
                    + urlsToCheck.size() + " channels, gen=" + gen + ")");
                pendingSearchTask = DEBOUNCER.schedule(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (STATE_LOCK) {
                            if (GENERATION.get() != gen) {
                                Log.d(TAG, "Debounced SEARCH cancelled (stale gen=" + gen + ")");
                                return;
                            }
                            markChecking(x30Obj, urlsToCheck);
                        }
                        dispatchChecks(x30Obj, urlsToCheck, gen, modeLabel);
                    }
                }, SEARCH_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
                return;
            }
        }

        dispatchChecks(x30Obj, urlsToCheck, gen, modeLabel);
    }

    private static void dispatchChecks(
        final Object x30Obj,
        final List<String> urlsToCheck,
        final long gen,
        final String modeLabel
    ) {
        triggerUiRefresh(x30Obj);
        final BatchStats stats = new BatchStats(urlsToCheck.size());
        Log.i(TAG, "Queued " + urlsToCheck.size() + " sequential " + modeLabel
            + " checks (gen=" + gen + ")");

        for (final String url : urlsToCheck) {
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    checkSingleStream(x30Obj, url, gen, stats);
                }
            });
        }
    }

    private static void checkSingleStream(Object x30Obj, String url, long gen, BatchStats stats) {
        if (GENERATION.get() != gen) {
            Log.d(TAG, "Skipped queued check (stale gen=" + gen + ", current=" + GENERATION.get() + "): " + url);
            return;
        }

        long startMs = SystemClock.elapsedRealtime();
        ProbeResult result = probeStream(url, gen, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);

        if (!result.ready && result.retryable && GENERATION.get() == gen) {
            Log.i(TAG, "Retrying once after " + RETRY_DELAY_MS + "ms [gen=" + gen + "] ("
                + result.detail + ") url=" + url);
            sleepQuietly(RETRY_DELAY_MS);
            if (GENERATION.get() == gen) {
                result = probeStream(url, gen, RETRY_CONNECT_TIMEOUT_MS, RETRY_READ_TIMEOUT_MS);
            }
        }

        synchronized (STATE_LOCK) {
            if (GENERATION.get() != gen) {
                Log.d(TAG, "Check ignored (stale gen=" + gen + ", current=" + GENERATION.get() + "): " + url);
                return;
            }
            removeFromChecking(x30Obj, url);
            setStreamResult(x30Obj, url, result.ready);
        }

        long elapsedMs = SystemClock.elapsedRealtime() - startMs;
        if (result.ready) {
            stats.readyCount.incrementAndGet();
        } else {
            stats.failedCount.incrementAndGet();
        }
        Log.i(TAG, "Check finished [gen=" + gen + "] " + elapsedMs + "ms status="
            + (result.ready ? "Stream ready" : "Check failed")
            + " (" + result.detail + ") url=" + url);

        if (stats.remaining.decrementAndGet() == 0 && GENERATION.get() == gen) {
            long totalMs = SystemClock.elapsedRealtime() - stats.startMs;
            Log.i(TAG, "Batch finished [gen=" + gen + "] total=" + totalMs + "ms (ready="
                + stats.readyCount.get() + ", failed=" + stats.failedCount.get() + ")");
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class ProbeResult {
        final boolean ready;
        final boolean retryable;
        final String detail;

        ProbeResult(boolean ready, boolean retryable, String detail) {
            this.ready = ready;
            this.retryable = retryable;
            this.detail = detail;
        }
    }

    private static ProbeResult probeStream(String initialUrl, long gen, int connectMs, int readMs) {
        if (!initialUrl.startsWith("http://") && !initialUrl.startsWith("https://")) {
            return new ProbeResult(false, false, "unsupported scheme");
        }

        String currentUrl = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (GENERATION.get() != gen) {
                return new ProbeResult(false, false, "cancelled");
            }

            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                URL url = new URL(currentUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Connection", "close");

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        return new ProbeResult(false, false, "HTTP " + code + " without Location");
                    }
                    URL nextUrl = new URL(url, location);
                    currentUrl = nextUrl.toString();
                    Log.d(TAG, "Redirect [" + code + "] -> " + currentUrl);
                    continue;
                }

                if (code < 200 || code >= 300) {
                    boolean retryable = (code == 403 || code == 429 || code == 502 || code == 503);
                    return new ProbeResult(false, retryable, "HTTP " + code);
                }

                in = conn.getInputStream();
                if (in == null) {
                    return new ProbeResult(false, true, "HTTP " + code + " null stream");
                }
                byte[] buf = new byte[512];
                int read = in.read(buf);
                if (read > 0) {
                    return new ProbeResult(true, false, "HTTP " + code + " bytes=" + read);
                }
                return new ProbeResult(false, true, "HTTP " + code + " EOF");
            } catch (Throwable t) {
                return new ProbeResult(false, true, t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return new ProbeResult(false, false, "too many redirects");
    }

    private static Object resolveHealthManager(Object d63Obj) {
        if (d63Obj == null) {
            return null;
        }
        try {
            Field vField = d63Obj.getClass().getField("v");
            Object f63Obj = vField.get(d63Obj);
            if (f63Obj == null) {
                return null;
            }
            Field eField = f63Obj.getClass().getField("e");
            return eField.get(f63Obj);
        } catch (Throwable t) {
            Log.e(TAG, "resolveHealthManager failed", t);
            return null;
        }
    }

    private static String extractStreamUrl(Object vu1Obj) {
        if (vu1Obj == null) {
            return null;
        }
        try {
            Field cField = vu1Obj.getClass().getField("c");
            Object val = cField.get(vu1Obj);
            return val instanceof String ? (String) val : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void clearCheckingSet(Object x30Obj) {
        try {
            Field fField = x30Obj.getClass().getField("f");
            Object fObj = fField.get(x30Obj);
            if (fObj instanceof Set) {
                ((Set<?>) fObj).clear();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearAllHealthState(Object x30Obj, boolean refreshUi) {
        try {
            Field fField = x30Obj.getClass().getField("f");
            Object fObj = fField.get(x30Obj);
            if (fObj instanceof Set) {
                ((Set<?>) fObj).clear();
            }

            Field eField = x30Obj.getClass().getField("e");
            Object eObj = eField.get(x30Obj);
            if (eObj instanceof ConcurrentHashMap) {
                ((ConcurrentHashMap<?, ?>) eObj).clear();
            }

            Field dField = x30Obj.getClass().getField("d");
            Object rj1Obj = dField.get(x30Obj);
            deleteStoreFiles(rj1Obj);

            Log.i(TAG, "Cleared in-memory and persisted health cache");
            if (refreshUi) {
                triggerUiRefresh(x30Obj);
            }
        } catch (Throwable t) {
            Log.e(TAG, "clearAllHealthState failed", t);
        }
    }

    private static void deleteStoreFiles(Object rj1Obj) {
        if (rj1Obj == null) {
            return;
        }
        try {
            Field aField = rj1Obj.getClass().getField("a");
            Object fileObj = aField.get(rj1Obj);
            if (fileObj instanceof File) {
                File f = (File) fileObj;
                if (f.exists()) {
                    f.delete();
                }
                File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
                if (tmp.exists()) {
                    tmp.delete();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "deleteStoreFiles failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static void markChecking(Object x30Obj, List<String> urls) {
        try {
            Field fField = x30Obj.getClass().getField("f");
            Object fObj = fField.get(x30Obj);
            if (fObj instanceof Set) {
                Set<String> checkingSet = (Set<String>) fObj;
                checkingSet.addAll(urls);
            }
        } catch (Throwable t) {
            Log.e(TAG, "markChecking failed", t);
        }
    }

    private static void removeFromChecking(Object x30Obj, String url) {
        try {
            Field fField = x30Obj.getClass().getField("f");
            Object fObj = fField.get(x30Obj);
            if (fObj instanceof Set) {
                ((Set<?>) fObj).remove(url);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setStreamResult(Object x30Obj, String url, boolean ok) {
        try {
            Method eMethod = x30Obj.getClass().getMethod("e", String.class, boolean.class);
            eMethod.invoke(x30Obj, url, ok);
        } catch (Throwable t) {
            Log.e(TAG, "setStreamResult failed for " + url, t);
        }
    }

    private static void triggerUiRefresh(Object x30Obj) {
        try {
            Method aMethod = x30Obj.getClass().getMethod("a");
            aMethod.invoke(x30Obj);
            Log.d(TAG, "Triggered UI refresh (x30.a)");
        } catch (Throwable t) {
            Log.e(TAG, "triggerUiRefresh failed", t);
        }
    }
}
