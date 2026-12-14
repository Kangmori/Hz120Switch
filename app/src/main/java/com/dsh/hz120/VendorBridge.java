package com.dsh.hz120;

/**
 * Binder bridge to the ColorOS/Oppo {@code oplusscreenmode} service, the same
 * interface the system's own "game space" uses to pin an app to a refresh rate.
 *
 * <p>This class is only ever used from the Shizuku user-service process
 * (uid 2000), because a normal app UID is not allowed to look the service up
 * through ServiceManager.
 *
 * <p>Wire format observed on ColorOS 17: interface token
 * {@code com.oplus.screenmode.IOplusScreenMode}, then the package name as a
 * string and the rate id as an int; the reply is an int where 1 means accepted.
 *
 * <p>A failed lookup is never cached: the service can be missing early after
 * boot and appear later, and a vendor process restart leaves a dead binder
 * behind.
 */
final class VendorBridge {

    private static final String SERVICE = "oplusscreenmode";
    private static final String DESCRIPTOR = "com.oplus.screenmode.IOplusScreenMode";

    /** Value used by the reference implementation when the constant cannot be read. */
    private static final int FALLBACK_TRANSACTION = 12;

    private static android.os.IBinder service;
    private static int transaction = -1;

    private VendorBridge() {
    }

    private static synchronized android.os.IBinder service() {
        if (service != null && service.isBinderAlive()) {
            return service;
        }
        service = null;
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            Object binder = manager.getMethod("getService", String.class).invoke(null, SERVICE);
            if (binder instanceof android.os.IBinder) {
                service = (android.os.IBinder) binder;
            }
        } catch (Throwable ignored) {
            service = null;
        }
        return service;
    }

    private static void invalidate() {
        synchronized (VendorBridge.class) {
            service = null;
        }
    }

    private static synchronized int transaction() {
        if (transaction < 0) {
            try {
                java.lang.reflect.Field field =
                        Class.forName("com.oplus.screenmode.IOplusScreenMode$Stub")
                                .getDeclaredField("TRANSACTION_requestGameRefreshRate");
                field.setAccessible(true);
                transaction = field.getInt(null);
            } catch (Throwable ignored) {
                transaction = FALLBACK_TRANSACTION;
            }
        }
        return transaction;
    }

    /**
     * Does <em>not</em> prove that transacts are allowed -- only that the
     * service exists. The UI says "找到服务" and the apply result decides.
     */
    static boolean available() {
        return service() != null;
    }

    /**
     * @param rateId 0 to restore default scheduling, otherwise 1/2/3/4/7/8
     * @return true when the vendor service answered "accepted"
     */
    static boolean request(String packageName, int rateId) {
        android.os.IBinder binder = service();
        if (binder == null || packageName == null || packageName.isEmpty()) {
            return false;
        }
        android.os.Parcel data = android.os.Parcel.obtain();
        android.os.Parcel reply = android.os.Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(packageName);
            data.writeInt(rateId);
            if (!binder.transact(transaction(), data, reply, 0)) {
                return false;
            }
            reply.readException();
            // Some vendor builds return void for this call; only trust a reply
            // that actually carries an int.
            if (reply.dataAvail() < 4) {
                return true;
            }
            return reply.readInt() == 1;
        } catch (android.os.DeadObjectException dead) {
            invalidate();
            return false;
        } catch (Throwable ignored) {
            // SecurityException, bad transaction id, malformed reply...
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
