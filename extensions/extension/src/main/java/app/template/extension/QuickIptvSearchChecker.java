package app.template.extension;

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
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@SuppressWarnings("unused")
public final class QuickIptvSearchChecker {

    private static final String TAG = "QuickIptvMorphe";
    private static final int WORKER_THREADS = 4;
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 6000;
    private static final String USER_AGENT = "QuickIPTVPlayer/1.0";

    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private static final Object STATE_LOCK = new Object();
    private static volatile String activeQuery = "";
    private static final Set<String> queuedForGeneration = Collections.synchronizedSet(new HashSet<String>());

    private static final ExecutorService POOL = Executors.newFixedThreadPool(
        WORKER_THREADS,
        new ThreadFactory() {
            private final AtomicInteger count = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "QuickIptvHealth-" + count.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        }
    );

    private static volatile boolean bgScanLogged = false;

    private QuickIptvSearchChecker() {
    }

    public static void logBackgroundScanBlocked() {
        if (!bgScanLogged) {
            bgScanLogged = true;
            Log.i(TAG, "Blocked full-playlist background scan (x30.f)");
        }
    }

    public static HashMap<Object, Object> clearPersistentStore(Object rj1Obj) {
        deleteStoreFiles(rj1Obj);
        Log.i(TAG, "Cleared persisted health store on startup (rj1.d)");
        return new HashMap<>();
    }

    public static void onSearchFiltered(Object d63Obj, String rawQuery, List<?> filteredChannels) {
        String query = rawQuery == null ? "" : rawQuery.trim();
        Object x30Obj = resolveHealthManager(d63Obj);
        if (x30Obj == null) {
            Log.w(TAG, "Could not resolve x30 from d63");
            return;
        }

        if (query.isEmpty()) {
            synchronized (STATE_LOCK) {
                if (!activeQuery.isEmpty()) {
                    long gen = GENERATION.incrementAndGet();
                    activeQuery = "";
                    queuedForGeneration.clear();
                    Log.i(TAG, "Search cleared -> gen=" + gen + ", cancelling active checks and clearing cache");
                    clearAllHealthState(x30Obj, true);
                }
            }
            return;
        }

        final long gen;
        final List<String> urlsToCheck = new ArrayList<>();
        boolean isNewQuery = false;

        synchronized (STATE_LOCK) {
            if (!query.equals(activeQuery)) {
                isNewQuery = true;
                gen = GENERATION.incrementAndGet();
                activeQuery = query;
                queuedForGeneration.clear();
                Log.i(TAG, "New search query=\"" + query + "\" gen=" + gen + " matchingRows="
                    + (filteredChannels == null ? 0 : filteredChannels.size()));
                clearAllHealthState(x30Obj, false);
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
        }

        if (urlsToCheck.isEmpty()) {
            if (isNewQuery) {
                triggerUiRefresh(x30Obj);
            }
            return;
        }

        markChecking(x30Obj, urlsToCheck);
        triggerUiRefresh(x30Obj);
        Log.i(TAG, "Queued " + urlsToCheck.size() + " stream checks for query=\"" + query + "\" gen=" + gen);

        for (final String url : urlsToCheck) {
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    checkSingleStream(x30Obj, url, gen);
                }
            });
        }
    }

    private static void checkSingleStream(Object x30Obj, String url, long gen) {
        if (GENERATION.get() != gen) {
            removeFromChecking(x30Obj, url);
            return;
        }

        Log.d(TAG, "Check start [gen=" + gen + "]: " + url);
        boolean ok = false;
        try {
            ok = probeStream(url, gen);
        } catch (Throwable t) {
            Log.w(TAG, "Check error [gen=" + gen + "] " + url + ": " + t.getMessage());
            ok = false;
        }

        if (GENERATION.get() != gen) {
            removeFromChecking(x30Obj, url);
            Log.d(TAG, "Check ignored (stale gen=" + gen + ", current=" + GENERATION.get() + "): " + url);
            return;
        }

        removeFromChecking(x30Obj, url);
        setStreamResult(x30Obj, url, ok);
        Log.i(TAG, "Check finished [gen=" + gen + "] status=" + (ok ? "Stream ready" : "Check failed") + " url=" + url);
    }

    private static boolean probeStream(String urlStr, long gen) {
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) {
            return false;
        }
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Icy-MetaData", "1");

            if (GENERATION.get() != gen) {
                return false;
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return false;
            }

            in = conn.getInputStream();
            if (in == null) {
                return false;
            }
            byte[] buf = new byte[512];
            int read = in.read(buf);
            return read > 0;
        } catch (Throwable t) {
            return false;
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
