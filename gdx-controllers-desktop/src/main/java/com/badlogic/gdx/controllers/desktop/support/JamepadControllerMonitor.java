package com.badlogic.gdx.controllers.desktop.support;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.controllers.ControllerListener;
import com.badlogic.gdx.controllers.desktop.JamepadControllerManager;
import com.badlogic.gdx.controllers.event.ControllerEvent;
import com.badlogic.gdx.controllers.event.ControllerEventQueue;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntMap;
import com.studiohartman.jamepad.ControllerIndex;
import com.studiohartman.jamepad.ControllerManager;
import com.studiohartman.jamepad.ControllerUnpluggedException;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Polls Jamepad off the application thread so that detecting a hotplug never costs a frame. The polling thread only calls
 * {@link ControllerManager#update()}; connecting, disconnecting and state changes are applied on the application thread, where the
 * listeners run.
 */
public class JamepadControllerMonitor implements Runnable {
    /** 60 Hz, enough to notice a hotplug within a frame or two while keeping the polling thread nearly idle. */
    private static final long POLL_SLEEP_MS = 16L;

    private final ControllerManager controllerManager;
    private final Array<ControllerListener> managerListeners;
    private final ControllerEventQueue eventQueue = new ControllerEventQueue();
    private final ControllerEventQueue.ControllerEventConsumer eventConsumer
        = new ControllerEventQueue.ControllerEventConsumer() {
            @Override
            public void consume(ControllerEvent event) {
                dispatch(event);
            }
        };
    private final IntMap<Tuple> indexToController
        = new IntMap<>(JamepadControllerManager.jamepadConfiguration.maxNumControllers);
    // temporary array for delaying connect messages
    private final Array<JamepadController> connectedControllers = new Array<JamepadController>();

    private volatile boolean running = true;
    /** Set by the polling thread when Jamepad saw a hotplug; taken by the application thread that reconciles. */
    private final AtomicBoolean pendingReconcile = new AtomicBoolean();
    private Thread pollingThread;

    public JamepadControllerMonitor(ControllerManager controllerManager, Array<ControllerListener> managerListeners) {
        this.controllerManager = controllerManager;
        this.managerListeners = managerListeners;

        reconcileControllers();
        // Events queued during the initial reconcile are delivered now, so getControllers() is filled in before the first frame.
        eventQueue.drain(eventConsumer);
    }

    public void start() {
        pollingThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    boolean controllersChanged;

                    synchronized (JamepadController.NATIVE_LOCK) {
                        // Re-checked under the lock: stop() may have run while this thread was asleep, and it must not touch the
                        // native library after quitSDLGamepad().
                        if (!running) {
                            break;
                        }
                        controllersChanged = controllerManager.update();
                    }

                    if (controllersChanged) {
                        pendingReconcile.set(true);
                    }

                    try {
                        Thread.sleep(POLL_SLEEP_MS);
                    } catch (InterruptedException ignored) {
                        // stop requested
                    }
                }
            }
        }, "gdx-jamepad-monitor");
        pollingThread.setDaemon(true);
        pollingThread.start();

        Gdx.app.postRunnable(this);
    }

    public void stop() {
        running = false;

        if (pollingThread != null) {
            pollingThread.interrupt();
            try {
                // Bounded, so disposing from a listener cannot hang the application thread on an in-flight native update.
                pollingThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            pollingThread = null;
        }
    }

    @Override
    public void run() {
        if (!running) {
            return;
        }

        // Taken before reconciling, so a hotplug reported during the reconcile schedules another one instead of being lost.
        if (pendingReconcile.getAndSet(false)) {
            reconcileControllers();
        }

        update();

        // Dispatched after the state has been polled, so every event of this frame reaches the listeners together.
        eventQueue.drain(eventConsumer);

        if (running) {
            Gdx.app.postRunnable(this);
        }
    }

    /**
     * Forwards a queued event to the manager's listeners, then to the listeners registered on the controller itself. Within each
     * group, a callback returning {@code true} ends the loop, matching the other backends.
     */
    private void dispatch(ControllerEvent event) {
        JamepadController controller = (JamepadController)event.controller;
        switch (event.type) {
            case ControllerEvent.CONNECTED:
                synchronized (managerListeners) {
                    for (int i = 0; i < managerListeners.size; i++) {
                        managerListeners.get(i).connected(controller);
                    }
                }
                Array<ControllerListener> own = controller.getListeners();
                for (int i = 0; i < own.size; i++) {
                    own.get(i).connected(controller);
                }
                break;
            case ControllerEvent.DISCONNECTED:
                synchronized (managerListeners) {
                    for (int i = 0; i < managerListeners.size; i++) {
                        managerListeners.get(i).disconnected(controller);
                    }
                }
                own = controller.getListeners();
                for (int i = 0; i < own.size; i++) {
                    own.get(i).disconnected(controller);
                }
                break;
            case ControllerEvent.BUTTON_DOWN:
                synchronized (managerListeners) {
                    for (int i = 0; i < managerListeners.size; i++) {
                        if (managerListeners.get(i).buttonDown(controller, event.code)) break;
                    }
                }
                own = controller.getListeners();
                for (int i = 0; i < own.size; i++) {
                    if (own.get(i).buttonDown(controller, event.code)) break;
                }
                break;
            case ControllerEvent.BUTTON_UP:
                synchronized (managerListeners) {
                    for (int i = 0; i < managerListeners.size; i++) {
                        if (managerListeners.get(i).buttonUp(controller, event.code)) break;
                    }
                }
                own = controller.getListeners();
                for (int i = 0; i < own.size; i++) {
                    if (own.get(i).buttonUp(controller, event.code)) break;
                }
                break;
            case ControllerEvent.AXIS:
                synchronized (managerListeners) {
                    for (int i = 0; i < managerListeners.size; i++) {
                        if (managerListeners.get(i).axisMoved(controller, event.code, event.amount)) break;
                    }
                }
                own = controller.getListeners();
                for (int i = 0; i < own.size; i++) {
                    if (own.get(i).axisMoved(controller, event.code, event.amount)) break;
                }
                break;
            default:
        }
    }

    private void reconcileControllers() {
        // Break old connections to help detect disconnected objects later.
        for (Tuple tuple : indexToController.values()) {
            JamepadController controller = tuple.controller;
            tuple.index = null;
            controller.setControllerIndex(null);
        }

        // Get already-connected controllers paired with their existing objects.
        // Create objects for new controllers, but don't send connect messages yet.
        connectedControllers.clear();
        int numControllers = JamepadControllerManager.jamepadConfiguration.maxNumControllers;
        synchronized (JamepadController.NATIVE_LOCK) {
            for (int i = 0; i < numControllers; i++) try {
                ControllerIndex controllerIndex = controllerManager.getControllerIndex(i);
                try {
                    int instanceID = controllerIndex.getDeviceInstanceID();
                    if (indexToController.containsKey(instanceID)) {
                        // Pre-existing controller, pair with existing object.
                        Tuple tuple1 = indexToController.get(instanceID);
                        tuple1.index = controllerIndex;
                        tuple1.controller.setControllerIndex(controllerIndex);
                    } else {
                        // New controller. Create new object, and store it for connect message later.
                        Tuple tuple1 = new Tuple(controllerIndex);
                        indexToController.put(instanceID, tuple1);
                        connectedControllers.add(tuple1.controller);
                    }
                } catch (ControllerUnpluggedException e) {
                    // controller not connected, no need to pair it
                }
            } catch (ArrayIndexOutOfBoundsException t) {
                // more controllers connected than we can handle according to our config
            }
        }

        // Remove disconnected objects.
        IntMap.Values<Tuple> values = indexToController.values();
        while (values.hasNext()) {
            Tuple tuple = values.next();
            if (tuple.index == null) {
                tuple.controller.setDisconnected();
                values.remove();
            }
        }

        // Queue connect messages; they are forwarded to the listeners with the rest of the frame's events.
        for (JamepadController controller : connectedControllers) {
            eventQueue.enqueueConnected(controller);
        }
    }

    private void update() {
        IntMap.Values<Tuple> values = indexToController.values();
        while (values.hasNext()) {
            Tuple tuple = values.next();
            JamepadController controller = tuple.controller;
            boolean connected = controller.update();

            if (!connected) {
                values.remove();
            }
        }
    }

    private class Tuple {
        public ControllerIndex index;
        public final JamepadController controller;

        public Tuple(ControllerIndex index) {
            this.index = index;
            this.controller = new JamepadController(index, eventQueue);
        }
    }
}
