package com.badlogic.gdx.controllers.desktop.support;

import com.badlogic.gdx.controllers.Controller;
import com.badlogic.gdx.controllers.ControllerListener;
import com.badlogic.gdx.controllers.ControllerMapping;
import com.badlogic.gdx.controllers.ControllerPowerLevel;
import com.badlogic.gdx.controllers.event.ControllerEventQueue;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntFloatMap;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.Logger;
import com.badlogic.gdx.utils.TimeUtils;
import com.studiohartman.jamepad.ControllerAxis;
import com.studiohartman.jamepad.ControllerButton;
import com.studiohartman.jamepad.ControllerIndex;
import com.studiohartman.jamepad.ControllerUnpluggedException;

import java.util.UUID;

public class JamepadController implements Controller {
    private static final IntMap<ControllerButton> CODE_TO_BUTTON = new IntMap<>(ControllerButton.values().length);
    private static final IntMap<ControllerAxis> CODE_TO_AXIS = new IntMap<>(ControllerAxis.values().length);
    private static final Logger logger = new Logger(JamepadController.class.getSimpleName());
    // ControllerButton.values() and ControllerAxis.values() is cached once, to avoid producing garbage every frame
    private static final ControllerButton[] CONTROLLER_BUTTON_VALUES = ControllerButton.values();
    private static final ControllerAxis[] CONTROLLER_AXIS_VALUES = ControllerAxis.values();

    /**
     * Guards every native Jamepad call. {@link JamepadControllerMonitor} calls {@code ControllerManager.update()} on its polling
     * thread, which closes and reopens the native controllers, while the application thread reads controller state. Jamepad's
     * {@code ControllerIndex} does no locking of its own, so an unguarded read can hit a closed native handle during a hotplug.
     */
    static final Object NATIVE_LOCK = new Object();

    static {
        for (ControllerButton button : CONTROLLER_BUTTON_VALUES) {
            CODE_TO_BUTTON.put(button.ordinal(), button);
        }

        for (ControllerAxis axis : CONTROLLER_AXIS_VALUES) {
            CODE_TO_AXIS.put(axis.ordinal(), axis);
        }
    }

    private final ControllerEventQueue eventQueue;
    private final Array<ControllerListener> listeners = new Array<ControllerListener>();
    private final IntMap<Boolean> buttonState = new IntMap<>();
    private final IntFloatMap axisState = new IntFloatMap();
    private final String uuid;
    private final String name;
    private ControllerIndex controllerIndex;
    private boolean connected = true;
    private Boolean canVibrate = null;
    private long vibrationEndMs;
    private int axisCount = -1;
    private int maxButtonIndex = -1;

    public JamepadController(ControllerIndex controllerIndex, ControllerEventQueue eventQueue) {
        this.controllerIndex = controllerIndex;
        this.eventQueue = eventQueue;
        this.uuid = UUID.randomUUID().toString();
        this.name = getInitialName();
        initializeState();
    }

    @Override
    public boolean getButton(final int buttonCode) {
        synchronized (NATIVE_LOCK) {
            try {
                ControllerButton button = toButton(buttonCode);
                return button != null && controllerIndex.isButtonPressed(button);
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }
            return false;
        }
    }

    @Override
    public float getAxis(final int axisCode) {
        synchronized (NATIVE_LOCK) {
            try {
                ControllerAxis axis = toAxis(axisCode);

                if (axis == null) {
                    return 0.0f;
                } else {
                    return controllerIndex.getAxisState(axis);
                }
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }
            return 0f;
        }
    }

    private String getInitialName() {
        try {
            return controllerIndex.getName();
        } catch (ControllerUnpluggedException | NullPointerException e) {
            // this is only called in the constructor, so disconnecting here wouldn't make sense
        }
        return "Unknown";
    }

    @Override
    public String getName() {
        return name;
    }

    public void setControllerIndex(ControllerIndex controllerIndex) {
        synchronized (NATIVE_LOCK) {
            this.controllerIndex = controllerIndex;
        }
    }

    public void setDisconnected() {
        boolean newlyDisconnected = false;
        synchronized (NATIVE_LOCK) {
            if (connected) {
                connected = false;
                newlyDisconnected = true;
                if (controllerIndex != null) {
                    logger.info("Failed querying controller at index: " + controllerIndex.getIndex());
                }
            }
        }

        if (newlyDisconnected) {
            // Queued instead of dispatched, so listeners never run while the native lock is held.
            eventQueue.enqueueDisconnected(this);
        }
    }

    @Override
    public void addListener(ControllerListener listener) {
        listeners.add(listener);
    }

    @Override
    public void removeListener(ControllerListener listener) {
        listeners.removeValue(listener, true);
    }

    /** The listeners registered on this controller; the manager forwards queued events to them. */
    public Array<ControllerListener> getListeners() {
        return listeners;
    }

    public boolean update() {
        updateButtonsState();
        updateAxisState();
        return connected;
    }

    private ControllerButton toButton(int buttonCode) {
        return CODE_TO_BUTTON.get(buttonCode);
    }

    private ControllerAxis toAxis(int axisCode) {
        return CODE_TO_AXIS.get(axisCode);
    }

    private void updateAxisState() {
        for (ControllerAxis axis : CONTROLLER_AXIS_VALUES) {
            int id = axis.ordinal();

            float value = getAxis(id);
            if (value != axisState.get(id, 0)) {
                if (logger.getLevel() == Logger.DEBUG) {
                    logger.debug("Axis [" + id + " - " + toAxis(id) + "] moved [" + value + "]");
                }
                eventQueue.enqueueAxis(this, id, value);
            }
            axisState.put(id, value);
        }
    }

    private void updateButtonsState() {
        for (ControllerButton button : CONTROLLER_BUTTON_VALUES) {
            int id = button.ordinal();

            boolean pressed = getButton(id);
            if (pressed != buttonState.get(id)) {
                if (pressed) {
                    eventQueue.enqueueButtonDown(this, id, 1f);
                } else {
                    eventQueue.enqueueButtonUp(this, id, 0f);
                }

                if (logger.getLevel() == Logger.DEBUG) {
                    logger.debug("Button [" + id + " - " + toButton(id) + "] is " + (pressed ? "pressed" : "released"));
                }
            }
            buttonState.put(id, pressed);
        }
    }

    private void initializeState() {
        for (ControllerAxis axis : CONTROLLER_AXIS_VALUES) {
            axisState.put(axis.ordinal(), 0);
        }

        for (ControllerButton button : CONTROLLER_BUTTON_VALUES) {
            buttonState.put(button.ordinal(), false);
        }
    }

    @Override
    public boolean canVibrate() {
        synchronized (NATIVE_LOCK) {
            if (canVibrate == null) {
                try {
                    canVibrate = controllerIndex.canVibrate();
                } catch (ControllerUnpluggedException | NullPointerException e) {
                    setDisconnected();
                    return false;
                }
            }

            return canVibrate;
        }
    }

    @Override
    public boolean isVibrating() {
        return canVibrate() && TimeUtils.millis() < vibrationEndMs;
    }

    @Override
    public void startVibration(int duration, float strength) {
        synchronized (NATIVE_LOCK) {
            try {
                if (controllerIndex.doVibration(strength, strength, duration)) {
                    vibrationEndMs = TimeUtils.millis() + duration;
                    canVibrate = true;
                }
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }
        }
    }

    @Override
    public void cancelVibration() {
        if (isVibrating()) {
            // starting a vibration of strength 0 cancels the last one
            startVibration(0, 0);
        }
    }

    @Override
    public String getUniqueId() {
        return uuid;
    }

    @Override
    public boolean supportsPlayerIndex() {
        return true;
    }

    @Override
    public int getPlayerIndex() {
        synchronized (NATIVE_LOCK) {
            try {
                return controllerIndex.getPlayerIndex();
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
                return PLAYER_IDX_UNSET;
            }
        }
    }

    @Override
    public void setPlayerIndex(int index) {
        synchronized (NATIVE_LOCK) {
            try {
                controllerIndex.setPlayerIndex(index);
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }
        }
    }

    @Override
    public int getMinButtonIndex() {
        return 0;
    }

    @Override
    public int getMaxButtonIndex() {
        synchronized (NATIVE_LOCK) {
            if (maxButtonIndex >= 0) {
                return maxButtonIndex;
            }

            maxButtonIndex = CODE_TO_BUTTON.size - 1;
            try {
                while (maxButtonIndex > 0 && !controllerIndex.isButtonAvailable(CODE_TO_BUTTON.get(maxButtonIndex))) {
                    maxButtonIndex--;
                }
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }

            return maxButtonIndex;
        }
    }

    @Override
    public int getAxisCount() {
        synchronized (NATIVE_LOCK) {
            if (axisCount >= 0) {
                return axisCount;
            }

            axisCount = CODE_TO_AXIS.size;
            try {
                while (axisCount > 0 && !controllerIndex.isAxisAvailable(CODE_TO_AXIS.get(axisCount - 1))) {
                    axisCount--;
                }
            } catch (ControllerUnpluggedException | NullPointerException e) {
                setDisconnected();
            }

            return axisCount;
        }
    }

    @Override
    public boolean isConnected() {
        synchronized (NATIVE_LOCK) {
            return connected && controllerIndex != null && controllerIndex.isConnected();
        }
    }

    @Override
    public ControllerMapping getMapping() {
        return JamepadMapping.getInstance();
    }

    @Override
    public ControllerPowerLevel getPowerLevel() {
        synchronized (NATIVE_LOCK) {
            try {
                switch (controllerIndex.getPowerLevel()) {
                    case POWER_MAX:
                    case POWER_FULL:
                        return ControllerPowerLevel.POWER_FULL;
                    case POWER_MEDIUM:
                        return ControllerPowerLevel.POWER_MEDIUM;
                    case POWER_LOW:
                        return ControllerPowerLevel.POWER_LOW;
                    case POWER_EMPTY:
                        return ControllerPowerLevel.POWER_EMPTY;
                    case POWER_WIRED:
                        return ControllerPowerLevel.POWER_WIRED;
                    default:
                        return ControllerPowerLevel.POWER_UNKNOWN;
                }
            } catch (Throwable t) {
                return ControllerPowerLevel.POWER_UNKNOWN;
            }
        }
    }
}
