package com.badlogic.gdx.controllers.event;

import com.badlogic.gdx.controllers.Controller;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.Pool;

/**
 * Thread safe queue of {@link ControllerEvent}s. Backends enqueue events from their input or lifecycle threads; the controller
 * manager drains the queue on the application thread and forwards the events to its listeners.
 */
public final class ControllerEventQueue {
    private final Array<ControllerEvent> queue = new Array<ControllerEvent>();
    private final Pool<ControllerEvent> eventPool = new Pool<ControllerEvent>() {
        @Override
        protected ControllerEvent newObject() {
            return new ControllerEvent();
        }
    };
    /** Serializes drains. Held while the consumer runs, never while another thread enqueues. */
    private final Object drainLock = new Object();
    /**
     * Spare batch buffers. A drain moves the queued events into one of them, so the consumer runs without blocking producers.
     * Pooling them keeps the steady state free of garbage, and one buffer per nesting level keeps a drain started by a consumer
     * from overwriting the batch its caller is still dispatching.
     */
    private final Array<Array<ControllerEvent>> batchPool = new Array<Array<ControllerEvent>>();

    public void enqueueConnected(Controller controller) {
        enqueue(controller, ControllerEvent.CONNECTED, 0, 0f);
    }

    public void enqueueDisconnected(Controller controller) {
        enqueue(controller, ControllerEvent.DISCONNECTED, 0, 0f);
    }

    public void enqueueButtonDown(Controller controller, int code, float amount) {
        enqueue(controller, ControllerEvent.BUTTON_DOWN, code, amount);
    }

    public void enqueueButtonUp(Controller controller, int code, float amount) {
        enqueue(controller, ControllerEvent.BUTTON_UP, code, amount);
    }

    public void enqueueAxis(Controller controller, int axis, float amount) {
        enqueue(controller, ControllerEvent.AXIS, axis, amount);
    }

    /**
     * Forwards every queued event to the consumer in enqueue order, then recycles it. The queue itself is not locked while the
     * consumer runs, so producers are never blocked by a slow listener; events enqueued during the drain, by the consumer or by
     * another thread, are forwarded by the next drain. If the consumer throws, the remaining events of the batch are discarded
     * instead of being forwarded again by the next drain, and the exception reaches the caller.
     */
    public void drain(ControllerEventConsumer consumer) {
        synchronized (drainLock) {
            Array<ControllerEvent> batch;
            synchronized (queue) {
                if (queue.size == 0) {
                    return;
                }
                batch = batchPool.size > 0 ? batchPool.pop() : new Array<ControllerEvent>();
                batch.addAll(queue);
                queue.clear();
            }

            try {
                for (int i = 0; i < batch.size; i++) {
                    consumer.consume(batch.get(i));
                }
            } finally {
                synchronized (queue) {
                    eventPool.freeAll(batch);
                }
                batch.clear();
                batchPool.add(batch);
            }
        }
    }

    private void enqueue(Controller controller, int type, int code, float amount) {
        synchronized (queue) {
            ControllerEvent event = eventPool.obtain();
            event.controller = controller;
            event.type = type;
            event.code = code;
            event.amount = amount;
            queue.add(event);
        }
    }

    public interface ControllerEventConsumer {
        void consume(ControllerEvent event);
    }
}
