package com.badlogic.gdx.controllers.desktop.support;

import com.badlogic.gdx.LifecycleListener;
import com.studiohartman.jamepad.ControllerManager;

public class JamepadShutdownHook implements LifecycleListener {
    private final ControllerManager controllerManager;
    private final JamepadControllerMonitor monitor;
    private boolean disposed;

    public JamepadShutdownHook(ControllerManager controllerManager, JamepadControllerMonitor monitor) {
        this.controllerManager = controllerManager;
        this.monitor = monitor;
    }

    /** @deprecated the polling monitor is owned by {@code JamepadControllerManager}, so pass it in. */
    @Deprecated
    public JamepadShutdownHook(ControllerManager controllerManager) {
        this(controllerManager, null);
    }

    @Override
    public void pause() {

    }

    @Override
    public void resume() {

    }

    /** Stops the polling thread and quits SDL. Safe to call more than once, from {@code dispose()} and the app lifecycle. */
    @Override
    public void dispose() {
        synchronized (this) {
            if (disposed) {
                return;
            }
            disposed = true;
        }

        if (monitor != null) {
            monitor.stop();
        }
        // Under the native lock, so quitting SDL never overlaps the polling thread's last ControllerManager.update().
        synchronized (JamepadController.NATIVE_LOCK) {
            controllerManager.quitSDLGamepad();
        }
    }
}
