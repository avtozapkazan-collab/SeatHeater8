package com.changan.seatheater;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ChanganClimateController {
    private static final String TAG = "ChanganClimateCtrl";
    private static final int STATUS_AVAILABLE = 0;

    public interface Listener {
        void onClimateStateChanged(ClimateState state);
    }

    private static volatile ChanganClimateController instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Object lock = new Object();

    private final ClimateState state = new ClimateState();
    private int retainCount = 0;

    private Object carObj;
    private Object propertyManagerObj;
    private Object callbackProxyObj;
    private boolean callbacksRegistered = false;
    private int singleZoneTempArea = ChanganVehicleProperties.AREA_FRONT_ROW;

    // Кэш reflection-методов android.car.*
    private Method mCarConnect;
    private Method mCarDisconnect;
    private Method mCarIsConnected;
    private Method mCarGetCarManager;

    private Method mRegisterCallback;
    private Method mUnregisterCallback;
    private Method mGetPropertyList;
    private Method mGetProperty;
    private Method mSetIntProperty;
    private Method mSetFloatProperty;
    private Method mSetBooleanProperty;

    private Method mValGetPropId;
    private Method mValGetAreaId;
    private Method mValGetStatus;
    private Method mValGetValue;

    private ChanganClimateController(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static ChanganClimateController getInstance(Context context) {
        if (instance == null) {
            synchronized (ChanganClimateController.class) {
                if (instance == null) {
                    instance = new ChanganClimateController(context);
                }
            }
        }
        return instance;
    }

    public ClimateState getCurrentState() {
        synchronized (lock) {
            return state.copy();
        }
    }

    public void retain(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
        boolean shouldConnect;
        synchronized (lock) {
            retainCount++;
            shouldConnect = (retainCount == 1) || (carObj == null);
        }
        if (shouldConnect) {
            connect();
        } else {
            notifyListener(listener);
        }
    }

    public void release(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
        boolean shouldDisconnect;
        synchronized (lock) {
            if (retainCount > 0) retainCount--;
            shouldDisconnect = (retainCount == 0);
        }
        if (shouldDisconnect) {
            disconnect();
        }
    }

    private final ServiceConnection carConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            ioExecutor.execute(() -> {
                try {
                    Object currentCar;
                    synchronized (lock) {
                        currentCar = carObj;
                    }
                    if (currentCar == null || mCarGetCarManager == null) return;

                    Object mgr = invokeUnwrapped(mCarGetCarManager, currentCar, "property");
                    if (mgr == null) {
                        updateConnection(
                                ClimateState.ConnectionStatus.UNAVAILABLE,
                                "CarPropertyManager недоступен",
                                "getCarManager(\"property\") вернул null"
                        );
                        return;
                    }

                    initPropertyManagerReflection(mgr);

                    synchronized (lock) {
                        propertyManagerObj = mgr;
                        state.connectionStatus = ClimateState.ConnectionStatus.CONNECTED;
                        state.statusMessage = "CarService подключён";
                        state.lastEventLog = "Подписка на свойства Changan HVAC...";
                    }
                    detectTempAreaId(mgr);
                    notifyAllListeners();

                    registerAllCallbacks(mgr);
                    syncAllInitialValues();
                } catch (SecurityException se) {
                    handleSecurityException("CarService.getCarManager", se);
                } catch (Throwable t) {
                    Throwable cause = unwrapCause(t);
                    if (cause instanceof SecurityException) {
                        handleSecurityException("CarService.getCarManager", (SecurityException) cause);
                        return;
                    }
                    Log.e(TAG, "onServiceConnected error", cause);
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Ошибка CarService: " + safeMsg(cause),
                            "Исключение подключения: " + safeMsg(cause)
                    );
                }
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (lock) {
                propertyManagerObj = null;
                callbackProxyObj = null;
                callbacksRegistered = false;
                state.connectionStatus = ClimateState.ConnectionStatus.DISCONNECTED;
                state.statusMessage = "CarService отключён";
            }
            notifyAllListeners();
        }
    };

    private void connect() {
        synchronized (lock) {
            if (carObj != null) {
                return;
            }
            state.connectionStatus = ClimateState.ConnectionStatus.CONNECTING;
            state.statusMessage = "Подключение к CarService...";
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            try {
                Class<?> carClass = Class.forName("android.car.Car");
                mCarConnect = carClass.getMethod("connect");
                mCarDisconnect = carClass.getMethod("disconnect");
                mCarIsConnected = carClass.getMethod("isConnected");
                mCarGetCarManager = carClass.getMethod("getCarManager", String.class);

                Method createCarWithConn = carClass.getMethod("createCar", Context.class, ServiceConnection.class);
                Object created = invokeUnwrapped(createCarWithConn, null, appContext, carConnection);
                if (created == null) {
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Car.createCar() недоступен на этом устройстве",
                            "Системный android.car.jar вернул null"
                    );
                    return;
                }
                synchronized (lock) {
                    carObj = created;
                }
                invokeUnwrapped(mCarConnect, created);
            } catch (ClassNotFoundException cnfe) {
                updateConnection(
                        ClimateState.ConnectionStatus.UNAVAILABLE,
                        "Нет системной библиотеки android.car",
                        "Устройство без android.car.jar"
                );
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("Car.createCar", (SecurityException) cause);
                } else {
                    Log.e(TAG, "Car connect failed", cause);
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Не удалось подключиться к CarService",
                            safeMsg(cause)
                    );
                }
            }
        });
    }

    private void disconnect() {
        Object mgr;
        Object proxy;
        Object currentCar;
        Method unreg;
        Method disconn;
        Method isConn;
        synchronized (lock) {
            mgr = propertyManagerObj;
            proxy = callbackProxyObj;
            currentCar = carObj;
            unreg = mUnregisterCallback;
            disconn = mCarDisconnect;
            isConn = mCarIsConnected;

            propertyManagerObj = null;
            callbackProxyObj = null;
            carObj = null;
            callbacksRegistered = false;
            state.connectionStatus = ClimateState.ConnectionStatus.DISCONNECTED;
            state.statusMessage = "CarService отключён";
        }
        if (mgr != null && proxy != null && unreg != null) {
            try {
                unreg.invoke(mgr, proxy);
            } catch (Throwable ignored) {
            }
        }
        if (currentCar != null && disconn != null) {
            try {
                boolean connected = isConn == null || Boolean.TRUE.equals(isConn.invoke(currentCar));
                if (connected) {
                    disconn.invoke(currentCar);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void initPropertyManagerReflection(Object mgr) throws Exception {
        Class<?> mgrClass = mgr.getClass();
        mGetPropertyList = findMethodOrNull(mgrClass, "getPropertyList");
        mGetProperty = findMethodOrNull(mgrClass, "getProperty", int.class, int.class);
        mSetIntProperty = findMethodOrNull(mgrClass, "setIntProperty", int.class, int.class, int.class);
        mSetFloatProperty = findMethodOrNull(mgrClass, "setFloatProperty", int.class, int.class, float.class);
        mSetBooleanProperty = findMethodOrNull(mgrClass, "setBooleanProperty", int.class, int.class, boolean.class);

        Class<?> valClass = Class.forName("android.car.hardware.CarPropertyValue");
        mValGetPropId = valClass.getMethod("getPropertyId");
        mValGetAreaId = valClass.getMethod("getAreaId");
        mValGetStatus = valClass.getMethod("getStatus");
        mValGetValue = valClass.getMethod("getValue");

        // Поддержка обоих вариантов Android 9/10: CarPropertyEventCallback и CarPropertyEventListener
        Class<?> callbackIface = findInterfaceOrNull("android.car.hardware.property.CarPropertyManager$CarPropertyEventCallback");
        if (callbackIface != null) {
            mRegisterCallback = findMethodOrNull(mgrClass, "registerCallback", callbackIface, int.class, float.class);
            mUnregisterCallback = findMethodOrNull(mgrClass, "unregisterCallback", callbackIface);
        }
        if (mRegisterCallback == null) {
            Class<?> listenerIface = findInterfaceOrNull("android.car.hardware.property.CarPropertyManager$CarPropertyEventListener");
            if (listenerIface != null) {
                callbackIface = listenerIface;
                mRegisterCallback = findMethodOrNull(mgrClass, "registerListener", listenerIface, int.class, float.class);
                mUnregisterCallback = findMethodOrNull(mgrClass, "unregisterListener", listenerIface);
            }
        }

        if (callbackIface != null) {
            callbackProxyObj = Proxy.newProxyInstance(
                    callbackIface.getClassLoader(),
                    new Class<?>[]{callbackIface},
                    (proxy, method, args) -> {
                        String mName = method.getName();
                        if ("onChangeEvent".equals(mName) && args != null && args.length >= 1 && args[0] != null) {
                            applyPropertyValue(args[0]);
                        } else if ("onErrorEvent".equals(mName) && args != null && args.length >= 2) {
                            int propId = ((Number) args[0]).intValue();
                            int zone = ((Number) args[1]).intValue();
                            String msg = "Ошибка HAL для "
                                    + ChanganVehicleProperties.hex(propId)
                                    + " (Area " + ChanganVehicleProperties.hex(zone) + ")";
                            synchronized (lock) {
                                state.lastEventLog = msg;
                            }
                            notifyAllListeners();
                        }
                        return null;
                    }
            );
        }
    }

    private void detectTempAreaId(Object mgr) {
        if (mGetPropertyList == null) return;
        try {
            Object rawList = invokeUnwrapped(mGetPropertyList, mgr);
            if (!(rawList instanceof List)) return;
            List<?> configs = (List<?>) rawList;
            Method mGetPropId = null;
            Method mGetAreaIds = null;
            for (Object cfg : configs) {
                if (cfg == null) continue;
                if (mGetPropId == null) {
                    mGetPropId = cfg.getClass().getMethod("getPropertyId");
                    mGetAreaIds = cfg.getClass().getMethod("getAreaIds");
                }
                int propId = ((Number) mGetPropId.invoke(cfg)).intValue();
                if (propId == ChanganVehicleProperties.HVAC_TEMPERATURE_SET) {
                    int[] areas = (int[]) mGetAreaIds.invoke(cfg);
                    if (areas != null && areas.length > 0) {
                        int chosen = areas[0];
                        for (int a : areas) {
                            if (a == ChanganVehicleProperties.AREA_FRONT_ROW) {
                                chosen = a;
                                break;
                            }
                            if (a == ChanganVehicleProperties.AREA_DRIVER) {
                                chosen = a;
                            }
                        }
                        synchronized (lock) {
                            singleZoneTempArea = chosen;
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void registerAllCallbacks(Object mgr) {
        synchronized (lock) {
            if (callbacksRegistered) return;
        }
        if (mRegisterCallback == null || callbackProxyObj == null) {
            synchronized (lock) {
                callbacksRegistered = true;
                state.lastEventLog = "CarPropertyManager подключён (режим опроса)";
            }
            notifyAllListeners();
            return;
        }

        int registeredCount = 0;
        for (int propId : ChanganVehicleProperties.ALL_OBSERVED_PROPERTIES) {
            try {
                Object res = invokeUnwrapped(mRegisterCallback, mgr, callbackProxyObj, propId, 0.0f);
                if (res == null || Boolean.TRUE.equals(res)) {
                    registeredCount++;
                }
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("registerCallback " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                    return;
                }
                Log.d(TAG, "Skip callback " + ChanganVehicleProperties.hex(propId) + ": " + safeMsg(cause));
            }
        }
        synchronized (lock) {
            callbacksRegistered = true;
            state.lastEventLog = "Подписано свойств: " + registeredCount
                    + "/" + ChanganVehicleProperties.ALL_OBSERVED_PROPERTIES.length;
        }
        notifyAllListeners();
    }

    public void syncAllInitialValues() {
        ioExecutor.execute(() -> {
            Object mgr;
            int tempArea;
            synchronized (lock) {
                mgr = propertyManagerObj;
                tempArea = singleZoneTempArea;
            }
            if (mgr == null || mGetProperty == null) return;

            readPropSafe(mgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_CABIN);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_OUTSIDE);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_CABIN);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_OUTSIDE);
            for (int area : ChanganVehicleProperties.HU_ENV_AREAS) {
                readPropSafe(mgr, ChanganVehicleProperties.HU_ENVIRONMENTAL_TEMP, area);
            }

            readPropSafe(mgr, ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON, ChanganVehicleProperties.AREA_ALL_HVAC);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_FAN_SPEED, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW);

            readPropSafe(mgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, tempArea);
            if (tempArea != ChanganVehicleProperties.AREA_DRIVER) {
                readPropSafe(mgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, ChanganVehicleProperties.AREA_DRIVER);
            }

            readPropSafe(mgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_MAX_DEFROST_ON, ChanganVehicleProperties.AREA_ALL_HVAC);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_DRIVER);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_PASSENGER);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_DRIVER);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_PASSENGER);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_ION_GENERATOR_ON, ChanganVehicleProperties.AREA_GLOBAL);
            readPropSafe(mgr, ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH, ChanganVehicleProperties.AREA_GLOBAL);
        });
    }

    private void readPropSafe(Object mgr, int propId, int areaId) {
        try {
            Object val = invokeUnwrapped(mGetProperty, mgr, propId, areaId);
            if (val != null) {
                applyPropertyValue(val);
            }
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            if (cause instanceof SecurityException) {
                handleSecurityException("getProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
            }
        }
    }

    private void applyPropertyValue(Object propValue) {
        try {
            int propId = ((Number) mValGetPropId.invoke(propValue)).intValue();
            int areaId = ((Number) mValGetAreaId.invoke(propValue)).intValue();
            int status = ((Number) mValGetStatus.invoke(propValue)).intValue();
            boolean isAvailable = (status == STATUS_AVAILABLE);
            Object raw = mValGetValue.invoke(propValue);

            synchronized (lock) {
                switch (propId) {
                    case ChanganVehicleProperties.HVAC_IN_OUT_TEMP: {
                        Integer temp = isAvailable ? parseValidTemp(raw) : null;
                        if (areaId == ChanganVehicleProperties.AREA_CABIN) {
                            state.cabinTemp = temp;
                        } else if (areaId == ChanganVehicleProperties.AREA_OUTSIDE) {
                            state.outsideTemp = temp;
                        }
                        state.canSensorsActive = (state.cabinTemp != null || state.outsideTemp != null || state.huEnvTemp != null);
                        break;
                    }
                    case ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR: {
                        Integer aq = isAvailable ? parseValidAirQuality(raw) : null;
                        if (areaId == ChanganVehicleProperties.AREA_CABIN) {
                            state.airQualityIn = aq;
                        } else if (areaId == ChanganVehicleProperties.AREA_OUTSIDE) {
                            state.airQualityOut = aq;
                        }
                        break;
                    }
                    case ChanganVehicleProperties.HU_ENVIRONMENTAL_TEMP: {
                        Integer env = isAvailable ? parseValidTemp(raw) : null;
                        if (env != null || state.huEnvTemp == null) {
                            state.huEnvTemp = env;
                        }
                        state.canSensorsActive = (state.cabinTemp != null || state.outsideTemp != null || state.huEnvTemp != null);
                        break;
                    }
                    case ChanganVehicleProperties.HVAC_POWER_ON:
                        if (isAvailable) state.powerOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_AC_ON:
                        if (isAvailable) state.acOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_MAX_AC_ON:
                        if (isAvailable) state.maxAcOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_AUTO_ON:
                        if (isAvailable) state.autoOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_RECIRC_ON:
                        if (isAvailable) state.recircOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON:
                        if (isAvailable) state.autoRecircOn = asBoolean(raw, false);
                        break;
                    case ChanganVehicleProperties.HVAC_FAN_SPEED:
                        if (isAvailable) state.fanSpeedTarget = clamp(asInt(raw, 0), 0, ChanganVehicleProperties.FAN_SPEED_MAX);
                        break;
                    case ChanganVehicleProperties.HVAC_FAN_SPEED_ACK:
                        if (isAvailable) state.fanSpeedAck = clamp(asInt(raw, 0), 0, ChanganVehicleProperties.FAN_SPEED_MAX);
                        break;
                    case ChanganVehicleProperties.HVAC_FAN_DIRECTION:
                        if (isAvailable) state.fanDirection = asInt(raw, ChanganVehicleProperties.FAN_DIR_FACE);
                        break;
                    case ChanganVehicleProperties.HVAC_TEMPERATURE_SET: {
                        if (isAvailable) {
                            Float t = parseValidSetTemp(raw);
                            if (t != null) state.targetTempSet = t;
                        }
                        break;
                    }
                    case ChanganVehicleProperties.HVAC_DEFROSTER:
                        if (isAvailable) {
                            boolean on = asInt(raw, 0) == 1;
                            if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_FRONT) {
                                state.frontDefrostOn = on;
                            } else if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_REAR) {
                                state.rearDefrostOn = on;
                            }
                        }
                        break;
                    case ChanganVehicleProperties.HVAC_MAX_DEFROST_ON:
                        if (isAvailable) state.maxDefrostOn = asBoolean(raw, false);
                        break;
                    case ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE:
                        if (isAvailable) {
                            int lvl = clamp(asInt(raw, 0), 0, 3);
                            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                                state.driverSeatHeat = lvl;
                            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                                state.passengerSeatHeat = lvl;
                            }
                        }
                        break;
                    case ChanganVehicleProperties.HVAC_SEAT_VENTILATION:
                        if (isAvailable) {
                            int lvl = clamp(asInt(raw, 0), 0, 3);
                            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                                state.driverSeatVent = lvl;
                            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                                state.passengerSeatVent = lvl;
                            }
                        }
                        break;
                    case ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT:
                        if (isAvailable) state.steeringWheelHeat = clamp(asInt(raw, 0), -2, 2);
                        break;
                    case ChanganVehicleProperties.HVAC_ION_GENERATOR_ON:
                        if (isAvailable) state.ionizerOn = asInt(raw, 0) == 1;
                        break;
                    case ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH:
                        if (isAvailable) state.autoDefogOn = asInt(raw, 0) == 1;
                        break;
                    default:
                        break;
                }
            }
            notifyAllListeners();
        } catch (Throwable ignored) {
        }
    }

    public void setPower(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, on ? 1 : 0,
                () -> state.powerOn = on);
    }

    public void setAc(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, on ? 1 : 0,
                () -> state.acOn = on);
    }

    public void setMaxAc(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, on ? 1 : 0,
                () -> state.maxAcOn = on);
    }

    public void setAuto(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, on ? 1 : 0,
                () -> state.autoOn = on);
    }

    public void setRecirc(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, on ? 1 : 0,
                () -> state.recircOn = on);
    }

    public void setAutoRecirc(boolean on) {
        sendBoolean(ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON, ChanganVehicleProperties.AREA_ALL_HVAC, on,
                () -> state.autoRecircOn = on);
    }

    public void setFanSpeed(int speed) {
        int clamped = clamp(speed, ChanganVehicleProperties.FAN_SPEED_MIN, ChanganVehicleProperties.FAN_SPEED_MAX);
        sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED, ChanganVehicleProperties.AREA_FRONT_ROW, clamped,
                () -> state.fanSpeedTarget = clamped);
    }

    public void setFanDirection(int direction) {
        sendInt(ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, direction,
                () -> state.fanDirection = direction);
    }

    public void setClimateTemp(float temp) {
        float clamped = clampTemp(temp);
        int targetArea;
        synchronized (lock) {
            targetArea = singleZoneTempArea;
        }
        sendFloat(ChanganVehicleProperties.HVAC_TEMPERATURE_SET, targetArea, clamped,
                () -> state.targetTempSet = clamped);
    }

    public void setFrontDefrost(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, on ? 1 : 0,
                () -> state.frontDefrostOn = on);
    }

    public void setRearDefrost(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, on ? 1 : 0,
                () -> state.rearDefrostOn = on);
    }

    public void setMaxDefrost(boolean on) {
        sendBoolean(ChanganVehicleProperties.HVAC_MAX_DEFROST_ON, ChanganVehicleProperties.AREA_ALL_HVAC, on,
                () -> state.maxDefrostOn = on);
    }

    public void setSeatHeat(int areaId, int level) {
        int clamped = clamp(level, 0, 3);
        sendInt(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId, clamped, () -> {
            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                state.driverSeatHeat = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                state.passengerSeatHeat = clamped;
            }
        });
    }

    public void setSeatVent(int areaId, int level) {
        int clamped = clamp(level, 0, 3);
        sendInt(ChanganVehicleProperties.HVAC_SEAT_VENTILATION, areaId, clamped, () -> {
            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                state.driverSeatVent = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                state.passengerSeatVent = clamped;
            }
        });
    }

    public void setSteeringWheelHeat(int level) {
        int clamped = clamp(level, -2, 2);
        sendInt(ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL, clamped,
                () -> state.steeringWheelHeat = clamped);
    }

    public void setIonizer(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_ION_GENERATOR_ON, ChanganVehicleProperties.AREA_GLOBAL, on ? 1 : 0,
                () -> state.ionizerOn = on);
    }

    public void setAutoDefog(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH, ChanganVehicleProperties.AREA_GLOBAL, on ? 1 : 0,
                () -> state.autoDefogOn = on);
    }

    private void sendInt(int propId, int areaId, int value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object mgr;
            Method setter;
            synchronized (lock) {
                mgr = propertyManagerObj;
                setter = mSetIntProperty;
            }
            if (mgr == null || setter == null) return;
            try {
                invokeUnwrapped(setter, mgr, propId, areaId, value);
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("setIntProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                } else {
                    recordWriteError(propId, areaId, cause);
                }
            }
        });
    }

    private void sendFloat(int propId, int areaId, float value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object mgr;
            Method setter;
            synchronized (lock) {
                mgr = propertyManagerObj;
                setter = mSetFloatProperty;
            }
            if (mgr == null || setter == null) return;
            try {
                invokeUnwrapped(setter, mgr, propId, areaId, value);
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("setFloatProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                    return;
                }
                if (propId == ChanganVehicleProperties.HVAC_TEMPERATURE_SET
                        && areaId == ChanganVehicleProperties.AREA_FRONT_ROW) {
                    try {
                        invokeUnwrapped(setter, mgr, propId, ChanganVehicleProperties.AREA_DRIVER, value);
                        synchronized (lock) {
                            singleZoneTempArea = ChanganVehicleProperties.AREA_DRIVER;
                        }
                        return;
                    } catch (Throwable ignored) {
                    }
                }
                recordWriteError(propId, areaId, cause);
            }
        });
    }

    private void sendBoolean(int propId, int areaId, boolean value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object mgr;
            Method setter;
            synchronized (lock) {
                mgr = propertyManagerObj;
                setter = mSetBooleanProperty;
            }
            if (mgr == null || setter == null) return;
            try {
                invokeUnwrapped(setter, mgr, propId, areaId, value);
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("setBooleanProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                } else {
                    recordWriteError(propId, areaId, cause);
                }
            }
        });
    }

    private void handleSecurityException(String where, SecurityException se) {
        Log.e(TAG, "SecurityException at " + where, se);
        updateConnection(
                ClimateState.ConnectionStatus.SECURITY_ERROR,
                "Нет привилегированных прав CarService (SecurityException)",
                where + ": " + safeMsg(se)
        );
    }

    private void recordWriteError(int propId, int areaId, Throwable t) {
        String msg = "Ошибка записи " + ChanganVehicleProperties.hex(propId)
                + " (Area " + ChanganVehicleProperties.hex(areaId) + "): " + safeMsg(t);
        Log.w(TAG, msg, t);
        synchronized (lock) {
            state.lastEventLog = msg;
        }
        notifyAllListeners();
    }

    private void updateConnection(ClimateState.ConnectionStatus status, String message, String log) {
        synchronized (lock) {
            state.connectionStatus = status;
            state.statusMessage = message;
            state.lastEventLog = log;
        }
        notifyAllListeners();
    }

    private void notifyAllListeners() {
        ClimateState snapshot = getCurrentState();
        mainHandler.post(() -> {
            for (Listener listener : listeners) {
                listener.onClimateStateChanged(snapshot);
            }
        });
    }

    private void notifyListener(Listener listener) {
        if (listener == null) return;
        ClimateState snapshot = getCurrentState();
        mainHandler.post(() -> listener.onClimateStateChanged(snapshot));
    }

    public static boolean openStockClimateDeepLink(Context context) {
        try {
            Intent deepLink = new Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(ChanganVehicleProperties.DEEP_LINK_STOCK_CLIMATE)
            );
            deepLink.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(deepLink);
            return true;
        } catch (Throwable ignored) {
        }
        try {
            Intent fallback = context.getPackageManager()
                    .getLaunchIntentForPackage(ChanganVehicleProperties.PKG_STOCK_CLIMATE);
            if (fallback == null) {
                fallback = context.getPackageManager()
                        .getLaunchIntentForPackage(ChanganVehicleProperties.PKG_FALLBACK_CLIMATE);
            }
            if (fallback != null) {
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object invokeUnwrapped(Method m, Object target, Object... args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException ite) {
            throw ite.getCause() != null ? ite.getCause() : ite;
        }
    }

    private static Throwable unwrapCause(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) {
            return t.getCause();
        }
        return t;
    }

    private static Method findMethodOrNull(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findInterfaceOrNull(String className) {
        try {
            Class<?> c = Class.forName(className);
            return c.isInterface() ? c : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer parseValidTemp(Object raw) {
        if (!(raw instanceof Number)) return null;
        int val = ((Number) raw).intValue();
        if (val == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < -60 || val > 120) {
            return null;
        }
        return val;
    }

    private static Integer parseValidAirQuality(Object raw) {
        if (!(raw instanceof Number)) return null;
        int val = ((Number) raw).intValue();
        if (val == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < 0) {
            return null;
        }
        return val;
    }

    private static Float parseValidSetTemp(Object raw) {
        if (!(raw instanceof Number)) return null;
        float val = ((Number) raw).floatValue();
        if (Math.round(val) == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < 10.0f || val > 40.0f) {
            return null;
        }
        return Math.round(val * 2.0f) / 2.0f;
    }

    private static int asInt(Object raw, int fallback) {
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
        return fallback;
    }

    private static boolean asBoolean(Object raw, boolean fallback) {
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof Number) return ((Number) raw).intValue() != 0;
        return fallback;
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static float clampTemp(float temp) {
        float rounded = Math.round(temp * 2.0f) / 2.0f;
        return Math.max(ChanganVehicleProperties.TEMP_MIN_C, Math.min(ChanganVehicleProperties.TEMP_MAX_C, rounded));
    }

    private static String safeMsg(Throwable t) {
        return t != null && t.getMessage() != null ? t.getMessage() : (t != null ? t.getClass().getSimpleName() : "unknown");
    }
}
