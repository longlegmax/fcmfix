package com.kooritea.fcmfix.xposed;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.kooritea.fcmfix.util.XposedUtils;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;


public class ReconnectManagerFix extends XposedModule {

    private Class<?> GcmChimeraService;
    private final Object timerHookLock = new Object();
    private boolean startHookFlag = false;
    private String hookedTimerSignature = null;
    private XC_MethodHook.Unhook timerToStringHook = null;
    private XC_MethodHook.Unhook timerSetTimeoutHook = null;
    private XC_MethodHook.Unhook discoveryHook = null;


    public ReconnectManagerFix(ClassLoader classLoader) {
        super(classLoader);
        this.addButton();
        this.startHookGcmServiceStart();
    }

    private boolean markReadyAndCheck() {
        synchronized (timerHookLock) {
            if (startHookFlag) {
                return true;
            }
            startHookFlag = true;
            return false;
        }
    }

    private static void unhookQuietly(XC_MethodHook.Unhook unhook) {
        if (unhook != null) {
            try {
                unhook.unhook();
            } catch (Throwable ignored) {
            }
        }
    }

    private void unhookTimerHooks() {
        XC_MethodHook.Unhook oldToString;
        XC_MethodHook.Unhook oldSetTimeout;
        synchronized (timerHookLock) {
            oldToString = timerToStringHook;
            oldSetTimeout = timerSetTimeoutHook;
            timerToStringHook = null;
            timerSetTimeoutHook = null;
            hookedTimerSignature = null;
        }
        unhookQuietly(oldToString);
        unhookQuietly(oldSetTimeout);
    }

    private void clearDiscoveryHook(XC_MethodHook.Unhook expected) {
        XC_MethodHook.Unhook toUnhook = null;
        synchronized (timerHookLock) {
            if (expected == null || discoveryHook == expected) {
                toUnhook = discoveryHook;
                discoveryHook = null;
            }
        }
        unhookQuietly(toUnhook);
    }

    @Override
    protected void onCanReadConfig() throws Throwable {
        if (markReadyAndCheck()) {
            this.checkVersion();
            onUpdateConfig();
        }
    }

    private void startHookGcmServiceStart() {
        this.GcmChimeraService = XposedHelpers.findClass("com.google.android.gms.gcm.GcmChimeraService", classLoader);
        try{
            XposedHelpers.findAndHookMethod(this.GcmChimeraService, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(final MethodHookParam param) throws Throwable {
                    if (markReadyAndCheck()) {
                        checkVersion();
                    }
                }
            });
        }catch (Throwable e){
            XposedBridge.log("GcmChimeraService hook 失败");
        }
    }

    public static final String configVersion = "v3";
    private void checkVersion() throws Throwable {
        if (isDetached() || context == null) {
            return;
        }
        final SharedPreferences sharedPreferences = context.getSharedPreferences("fcmfix_config", Context.MODE_PRIVATE);
        String versionName = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        long versionCode = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).getLongVersionCode();
        if(versionCode < 213916046){
            unhookTimerHooks();
            printLog("当前为旧版GMS，请使用0.4.1版本FCMFIX，禁用重连修复功能");
            return;
        }
        if (!sharedPreferences.getBoolean("isInit", false) || !sharedPreferences.getString("config_version", "").equals(configVersion)) {
            unhookTimerHooks();
            printLog("fcmfix_config init", true);
            SharedPreferences.Editor editor = sharedPreferences.edit();
            editor.putBoolean("isInit", true);
            editor.putBoolean("enable", false);
            editor.putLong("heartbeatInterval", 0L);
            editor.putLong("reconnInterval", 0L);
            editor.putString("gms_version", versionName);
            editor.putLong("gms_version_code", versionCode);
            editor.putString("config_version", configVersion);
            editor.putString("timer_class", "");
            editor.putString("timer_settimeout_method", "");
            editor.putString("timer_alarm_type_property", "");
            editor.apply();
            printLog("正在更新hook位置", true);
            findAndUpdateHookTarget(sharedPreferences);
            return;
        }
        if (!sharedPreferences.getString("gms_version", "").equals(versionName) ) {
            unhookTimerHooks();
            printLog("gms已更新: " + sharedPreferences.getString("gms_version", "") + "(" + sharedPreferences.getLong("gms_version_code", 0) + ")" + "->" + versionName + "(" +versionCode + ")", true);
            SharedPreferences.Editor editor = sharedPreferences.edit();
            editor.putString("gms_version", versionName);
            editor.putLong("gms_version_code", versionCode);
            editor.putBoolean("enable", false);
            editor.apply();
            printLog("正在更新hook位置", true);
            findAndUpdateHookTarget(sharedPreferences);
            return;
        }
        if (!sharedPreferences.getBoolean("enable", false)) {
            unhookTimerHooks();
            printLog("当前配置文件enable标识为false，FCMFIX退出", true);
            return;
        }
        startHook();
    }

    protected void startHook() {
        if (isDetached() || context == null) {
            return;
        }
        final SharedPreferences sharedPreferences = context.getSharedPreferences("fcmfix_config", Context.MODE_PRIVATE);
        final String timerClassName = sharedPreferences.getString("timer_class", "");
        final String alarmTypeProperty = sharedPreferences.getString("timer_alarm_type_property", "");
        final String setTimeoutMethod = sharedPreferences.getString("timer_settimeout_method", "");
        if (timerClassName == null || timerClassName.isEmpty() || setTimeoutMethod == null || setTimeoutMethod.isEmpty()) {
            unhookTimerHooks();
            printLog("ReconnectManagerFix hook 目标配置为空，跳过 hook", true);
            return;
        }
        final String targetSignature = timerClassName + "|" + setTimeoutMethod + "|" + alarmTypeProperty;
        XC_MethodHook.Unhook oldToString;
        XC_MethodHook.Unhook oldSetTimeout;
        synchronized (timerHookLock) {
            if (isDetached()) {
                return;
            }
            if (targetSignature.equals(hookedTimerSignature) && timerToStringHook != null && timerSetTimeoutHook != null) {
                return;
            }
            oldToString = timerToStringHook;
            oldSetTimeout = timerSetTimeoutHook;
            timerToStringHook = null;
            timerSetTimeoutHook = null;
            hookedTimerSignature = null;
        }
        unhookQuietly(oldToString);
        unhookQuietly(oldSetTimeout);

        printLog("timer_class: " + timerClassName, true);
        printLog("timer_alarm_type_property: " + alarmTypeProperty, true);
        printLog("timer_settimeout_method: " + setTimeoutMethod, true);
        final Class<?> timerClazz = XposedHelpers.findClass(timerClassName, classLoader);
        XC_MethodHook.Unhook newToStringHook = null;
        XC_MethodHook.Unhook newSetTimeoutHook = null;
        XC_MethodHook.Unhook replacedToString = null;
        XC_MethodHook.Unhook replacedSetTimeout = null;
        boolean installed = false;
        try {
            synchronized (timerHookLock) {
                if (isDetached()) {
                    return;
                }
                if (targetSignature.equals(hookedTimerSignature) && timerToStringHook != null && timerSetTimeoutHook != null) {
                    return;
                }
                replacedToString = timerToStringHook;
                replacedSetTimeout = timerSetTimeoutHook;
                timerToStringHook = null;
                timerSetTimeoutHook = null;
                hookedTimerSignature = null;
                newToStringHook = XposedHelpers.findAndHookMethod(timerClazz, "toString", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        String alarmType = (String) XposedUtils.getObjectFieldByPath(param.thisObject, sharedPreferences.getString("timer_alarm_type_property", ""));
                        if("GCM_HB_ALARM".equals(alarmType) || "GCM_CONN_ALARM".equals(alarmType)){
                            long hinterval = sharedPreferences.getLong("heartbeatInterval", 0L);
                            long cinterval = sharedPreferences.getLong("reconnInterval", 0L);
                            if((hinterval > 1000) || (cinterval > 1000)){
                                param.setResult(param.getResult() + "[fcmfix locked]");
                            }
                        }
                    }
                });
                newSetTimeoutHook = XposedHelpers.findAndHookMethod(timerClazz, setTimeoutMethod, long.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        // 修改心跳间隔
                        String alarmType = (String) XposedUtils.getObjectFieldByPath(param.thisObject, sharedPreferences.getString("timer_alarm_type_property", ""));
                        if ("GCM_HB_ALARM".equals(alarmType)) {
                            long interval = sharedPreferences.getLong("heartbeatInterval", 0L);
                            if(interval > 1000){
                                param.args[0] = interval;
                            }
                        }
                        if ("GCM_CONN_ALARM".equals(alarmType)) {
                            long interval = sharedPreferences.getLong("reconnInterval", 0L);
                            if(interval > 1000){
                                param.args[0] = interval;
                            }
                        }
                    }

                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        // 防止计时器出现负数计时,分别是心跳计时和重连计时
                        String alarmType = (String) XposedUtils.getObjectFieldByPath(param.thisObject, sharedPreferences.getString("timer_alarm_type_property", ""));
                        if ("GCM_HB_ALARM".equals(alarmType) || "GCM_CONN_ALARM".equals(alarmType)) {
                            Field maxField = null;
                            long maxFieldValue = 0L;
                            for(Field field : timerClazz.getDeclaredFields()){
                                if(field.getType() == long.class){
                                    long fieldValue = (long)XposedHelpers.getObjectField(param.thisObject,field.getName());
                                    if(maxField == null || fieldValue > maxFieldValue){
                                        maxField = field;
                                        maxFieldValue = fieldValue;
                                    }
                                }
                            }
                            final Timer timer = new Timer("ReconnectManagerFix");
                            final Field finalMaxField = maxField;
                            timer.schedule(new TimerTask() {
                                @Override
                                public void run() {
                                    long nextConnectionTime = XposedHelpers.getLongField(param.thisObject, finalMaxField.getName());
                                    if (nextConnectionTime != 0 && nextConnectionTime - SystemClock.elapsedRealtime() < -60000) {
                                        context.sendBroadcast(new Intent("com.google.android.intent.action.GCM_RECONNECT"));
                                        printLog("Send broadcast GCM_RECONNECT", true);
                                    }
                                    timer.cancel();
                                }
                            }, (long) param.args[0] + 5000);
                        }
                    }
                });
                if (!isDetached()) {
                    timerToStringHook = newToStringHook;
                    timerSetTimeoutHook = newSetTimeoutHook;
                    hookedTimerSignature = targetSignature;
                    installed = true;
                }
            }
        } finally {
            unhookQuietly(replacedToString);
            unhookQuietly(replacedSetTimeout);
            if (!installed) {
                unhookQuietly(newToStringHook);
                unhookQuietly(newSetTimeoutHook);
            }
        }
    }

    private void findAndUpdateHookTarget(final SharedPreferences sharedPreferences){
        clearDiscoveryHook(null);
        final SharedPreferences.Editor editor = sharedPreferences.edit();
        try{
            Class<?> heartbeatChimeraAlarm =  XposedHelpers.findClass("com.google.android.gms.gcm.connection.HeartbeatChimeraAlarm",classLoader);
            Class<?> timerClass = heartbeatChimeraAlarm.getConstructors()[0].getParameterTypes()[3];
            if (timerClass.getDeclaredMethods().length == 0) {
                timerClass = timerClass.getSuperclass();
            }
            editor.putString("timer_class", timerClass.getName());
            for(Method method : timerClass.getDeclaredMethods()){
                if(method.getParameterTypes().length == 1 && method.getParameterTypes()[0] == long.class && Modifier.isFinal(method.getModifiers()) && Modifier.isPublic(method.getModifiers())){
                    editor.putString("timer_settimeout_method", method.getName());
                    break;
                }
            }
            for(final Field timerClassField : timerClass.getDeclaredFields()){
                if(Modifier.isFinal(timerClassField.getModifiers()) && Modifier.isPublic(timerClassField.getModifiers())){
                    final Class<?> alarmClass = timerClassField.getType();
                    final AtomicBoolean isFinish = new AtomicBoolean(false);
                    final AtomicReference<XC_MethodHook.Unhook> currentHookRef = new AtomicReference<>();
                    Constructor alarmClassConstructor = null;
		            for (Constructor constructor: alarmClass.getConstructors()) {
			            Class[] pts = constructor.getParameterTypes();
			            if (alarmClassConstructor == null || pts.length > alarmClassConstructor.getParameterCount()) {
                            if (pts[0] == Context.class && pts[1] == int.class && pts[2] == String.class)
				                alarmClassConstructor = constructor;
			            }
		            }
                    if(alarmClassConstructor == null) throw new Throwable("未找到构造函数");
                    XC_MethodHook.Unhook newDiscoveryHook = XposedBridge.hookMethod(alarmClassConstructor, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(final MethodHookParam param) {
                            if(isDetached() || isFinish.get()){
                                return;
                            }
                            for(Field field : alarmClass.getDeclaredFields()){
                                if(field.getType() == String.class && Modifier.isFinal(field.getModifiers()) && Modifier.isPrivate(field.getModifiers())){
                                    if(param.args[2] != null && XposedHelpers.getObjectField(param.thisObject, field.getName()) == param.args[2]){
                                        if(!isFinish.compareAndSet(false, true)){
                                            return;
                                        }
                                        XC_MethodHook.Unhook currentHook = currentHookRef.get();
                                        if (currentHook != null) {
                                            clearDiscoveryHook(currentHook);
                                        }
                                        SharedPreferences.Editor editor = sharedPreferences.edit();
                                        editor.putString("timer_alarm_type_property", timerClassField.getName() + "." + field.getName());
                                        editor.putBoolean("enable", true);
                                        editor.apply();
                                        printLog("更新hook位置成功", true);
                                        sendNotification("自动更新配置文件成功");
                                        startHook();
                                        return;
                                    }
                                }
                            }
                            printLog("自动寻找hook点失败: 未找到目标方法", true);
                        }
                    });
                    currentHookRef.set(newDiscoveryHook);
                    XC_MethodHook.Unhook toUnhook = null;
                    synchronized (timerHookLock) {
                        if (isDetached() || isFinish.get()) {
                            toUnhook = newDiscoveryHook;
                        } else {
                            toUnhook = discoveryHook;
                            discoveryHook = newDiscoveryHook;
                        }
                    }
                    unhookQuietly(toUnhook);
                    break;
                }
            }
        }catch (Throwable e){
            editor.putBoolean("enable", false);
            printLog("自动寻找hook点失败"+e.getMessage(), true);
            this.sendNotification("自动更新配置文件失败", "未能找到hook点，已禁用重连修复和固定心跳功能。");
            e.printStackTrace();
        }
        editor.apply();
    }

    private void addButton(){
        XposedHelpers.findAndHookMethod("com.google.android.gms.gcm.GcmChimeraDiagnostics", classLoader, "onCreate", Bundle.class, new XC_MethodHook() {
            @SuppressLint("SetTextI18n")
            @Override
            protected void afterHookedMethod(final MethodHookParam param) {
                ViewGroup viewGroup = ((Window)XposedHelpers.callMethod(param.thisObject, "getWindow")).getDecorView().findViewById(android.R.id.content);
                LinearLayout linearLayout = (LinearLayout)viewGroup.getChildAt(0);
                LinearLayout linearLayout2 = (LinearLayout)linearLayout.getChildAt(0);

                Button reConnectButton = new Button((ContextWrapper)param.thisObject);
                reConnectButton.setText("RECONNECT");
                reConnectButton.setOnClickListener(view -> {
                    context.sendBroadcast(new Intent("com.google.android.intent.action.GCM_RECONNECT"));
                    printLog("Send broadcast GCM_RECONNECT", true);
                });
                linearLayout2.addView(reConnectButton);

                Button openFcmFixButton = new Button((ContextWrapper)param.thisObject);
                openFcmFixButton.setText("打开FCMFIX");
                openFcmFixButton.setOnClickListener(view -> {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    intent.setPackage("com.kooritea.fcmfix");
                    intent.setComponent(new ComponentName("com.kooritea.fcmfix","com.kooritea.fcmfix.MainActivity"));
                    context.startActivity(intent);
                });
                linearLayout2.addView(openFcmFixButton);
            }
        });
    }
}
