package top.niunaijun.blackbox.fake.frameworks;

import static org.junit.Assert.assertEquals;

import android.os.DeadObjectException;
import android.os.RemoteException;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import top.niunaijun.blackbox.core.system.am.IBActivityManagerService;

public class BActivityManagerLaunchRetryTest {
    @Test
    public void startActivityWithResultRetriesLookupWhenServiceAppearsBeforeDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        IBActivityManagerService service = service((proxy, method, args) -> {
            if (method.getName().equals("startActivityWithResult")) {
                dispatches.incrementAndGet();
                return 23;
            }
            return defaultValue(method.getReturnType());
        });
        TestBActivityManager manager = new TestBActivityManager(null, service);

        int result = manager.startActivityWithResult(null, 10);

        assertEquals(23, result);
        assertEquals(2, manager.lookups.get());
        assertEquals(1, dispatches.get());
    }

    @Test
    public void startActivityWithResultDoesNotRetryAfterTransportException() {
        AtomicInteger dispatches = new AtomicInteger();
        IBActivityManagerService service = service((proxy, method, args) -> {
            if (method.getName().equals("startActivityWithResult")) {
                dispatches.incrementAndGet();
                throw new RemoteException("transport failed after dispatch");
            }
            return defaultValue(method.getReturnType());
        });
        TestBActivityManager manager = new TestBActivityManager(service);

        int result = manager.startActivityWithResult(null, 10);

        assertEquals(BActivityManager.RESULT_LAUNCH_OUTCOME_UNKNOWN, result);
        assertEquals(1, manager.lookups.get());
        assertEquals(1, dispatches.get());
        assertEquals(0, manager.cacheClears.get());
    }

    @Test
    public void startActivityWithResultClearsCacheOnceAndDoesNotRetryWhenServiceDies() {
        AtomicInteger dispatches = new AtomicInteger();
        IBActivityManagerService service = service((proxy, method, args) -> {
            if (method.getName().equals("startActivityWithResult")) {
                dispatches.incrementAndGet();
                throw new DeadObjectException("service died after dispatch");
            }
            return defaultValue(method.getReturnType());
        });
        TestBActivityManager manager = new TestBActivityManager(service);

        int result = manager.startActivityWithResult(null, 10);

        assertEquals(BActivityManager.RESULT_LAUNCH_OUTCOME_UNKNOWN, result);
        assertEquals(1, manager.lookups.get());
        assertEquals(1, dispatches.get());
        assertEquals(1, manager.cacheClears.get());
    }

    @Test
    public void legacyStartActivityDoesNotRetryAfterUncertainDispatchException() {
        AtomicInteger dispatches = new AtomicInteger();
        IBActivityManagerService service = service((proxy, method, args) -> {
            if (method.getName().equals("startActivity")) {
                dispatches.incrementAndGet();
                throw new RemoteException("transport failed after dispatch");
            }
            return defaultValue(method.getReturnType());
        });
        TestBActivityManager manager = new TestBActivityManager(service);

        manager.startActivity(null, 10);

        assertEquals(1, manager.lookups.get());
        assertEquals(1, dispatches.get());
        assertEquals(0, manager.cacheClears.get());
    }

    private static IBActivityManagerService service(InvocationHandler handler) {
        return (IBActivityManagerService) Proxy.newProxyInstance(
                IBActivityManagerService.class.getClassLoader(),
                new Class<?>[]{IBActivityManagerService.class},
                handler);
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive() || returnType == void.class) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == char.class) {
            return '\0';
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == float.class) {
            return 0F;
        }
        return 0D;
    }

    private static final class TestBActivityManager extends BActivityManager {
        private final List<IBActivityManagerService> services;
        private final AtomicInteger lookups = new AtomicInteger();
        private final AtomicInteger cacheClears = new AtomicInteger();

        private TestBActivityManager(IBActivityManagerService... services) {
            this.services = Arrays.asList(services);
        }

        @Override
        public IBActivityManagerService getService() {
            int lookup = lookups.getAndIncrement();
            return lookup < services.size() ? services.get(lookup) : null;
        }

        @Override
        public void clearServiceCache() {
            cacheClears.incrementAndGet();
        }
    }
}
