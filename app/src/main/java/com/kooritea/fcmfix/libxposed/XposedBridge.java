package com.kooritea.fcmfix.libxposed;

import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

public final class XposedBridge {

    private static volatile XposedInterface xposedInterface;
    private static final Set<HookHandleWrapper> ACTIVE_HANDLES = ConcurrentHashMap.newKeySet();

    private XposedBridge() {
    }

    public static void init(XposedInterface xposed) {
        if (xposed == null) {
            throw new IllegalArgumentException("xposedInterface must not be null");
        }
        xposedInterface = xposed;
    }

    public static void log(String text) {
        Log.i("fcmfix", text);
    }

    public static SharedPreferences getRemotePreferences(String group) {
        return requireInit().getRemotePreferences(group);
    }

    public static XC_MethodHook.Unhook hookMethod(Member member, XC_MethodHook callback) {
        XposedInterface xposed = requireInit();
        if (!(member instanceof Method) && !(member instanceof Constructor<?>)) {
            throw new IllegalArgumentException("Only Method/Constructor can be hooked");
        }
        if (callback == null) {
            throw new IllegalArgumentException("Hook callback must not be null");
        }

        XposedInterface.HookHandle handle = xposed.hook((Executable) member)
                .intercept(chain -> {
                    XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
                    param.method = chain.getExecutable();
                    param.thisObject = chain.getThisObject();
                    param.args = chain.getArgs().toArray(new Object[0]);

                    callback.beforeHookedMethod(param);
                    if (!param.isReturnEarly()) {
                        try {
                            param.setResult(chain.proceed(param.args));
                        } catch (Throwable t) {
                            param.setThrowable(t);
                        }
                        param.resetReturnEarly();
                    }
                    callback.afterHookedMethod(param);

                    if (param.hasThrowable()) {
                        throw param.getThrowable();
                    }
                    return param.getResult();
                });

        HookHandleWrapper wrapper = new HookHandleWrapper(handle);
        ACTIVE_HANDLES.add(wrapper);
        return callback.new Unhook(wrapper);
    }

    public static void unhookAll() {
        for (HookHandleWrapper wrapper : ACTIVE_HANDLES) {
            try {
                wrapper.unhook();
            } catch (Throwable t) {
                Log.w("fcmfix", "Failed to unhook handle: " + t.getMessage());
            }
        }
    }

    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args) throws Throwable {
        XposedInterface xposed = requireInit();
        Object[] safeArgs = args != null ? args : new Object[0];
        if (method instanceof Method) {
            Method m = (Method) method;
            XposedInterface.Invoker<?, Method> invoker = xposed.getInvoker(m);
            invoker.setType(XposedInterface.Invoker.Type.ORIGIN);
            try {
                return invoker.invoke(thisObject, safeArgs);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }
        if (method instanceof Constructor<?>) {
            Constructor<?> c = (Constructor<?>) method;
            XposedInterface.CtorInvoker<?> invoker = xposed.getInvoker(c);
            invoker.setType(XposedInterface.Invoker.Type.ORIGIN);
            try {
                return invoker.newInstance(safeArgs);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }
        throw new IllegalArgumentException("Unsupported member type: " + method);
    }

    static final class HookHandleWrapper {
        private final XposedInterface.HookHandle handle;
        private final AtomicBoolean unhooked = new AtomicBoolean(false);

        HookHandleWrapper(XposedInterface.HookHandle handle) {
            this.handle = handle;
        }

        void unhook() {
            if (!unhooked.compareAndSet(false, true)) {
                return;
            }
            ACTIVE_HANDLES.remove(this);
            handle.unhook();
        }
    }

    private static XposedInterface requireInit() {
        XposedInterface xposed = xposedInterface;
        if (xposed == null) {
            throw new IllegalStateException("XposedBridge not initialized");
        }
        return xposed;
    }
}
