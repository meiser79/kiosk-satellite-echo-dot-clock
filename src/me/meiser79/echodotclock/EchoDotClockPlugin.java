// SPDX-License-Identifier: Apache-2.0
package me.meiser79.echodotclock;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Lights the Timer and Alarm marks of the Echo Dot with Clock (5th gen)'s
 * display from Kiosk Satellite's timers and alarms.
 *
 * The LineageOS Kiosk Satellite Edition image draws the display with
 * cheesecake-clockd, whose ClockDisplayService takes the marks and text in
 * place of the time. This plugin binds to it through
 * PluginHost.applicationContext(), follows timers.state and alarm.state and
 * sends them there. With the countdown on it also sends the time left on a
 * timer as the text. The service drops what the plugin sent when the plugin
 * or Kiosk Satellite stops, so nothing stays on the display.
 */
public final class EchoDotClockPlugin implements KioskPlugin {
    static final long BLINK_MS = 500;
    /** How often the countdown looks for a new second. */
    static final long COUNTDOWN_MS = 250;
    /** How soon a lost clock display is tried again. */
    static final long RETRY_MS = 5000;

    static final String ALARM_SET = "When an alarm is set";
    static final String ALARM_GOING = "While an alarm rings or is snoozed";
    static final String OFF = "Off";
    static final String TIMER_ANY = "While a timer runs, is paused or rings";
    static final String TIMER_RUNNING = "While a timer runs or rings";

    /** The image's clock display service. Replaced in the tests. */
    interface Display {
        /** Called first. False on a device without the service. */
        boolean open(PluginHost host);
        /** Sends both marks and the text, binding first when needed. */
        void show(boolean timer, boolean alarm, String text) throws Exception;
        /** Takes back what was sent and unbinds. */
        void close();
    }

    /** Runs a task now and others repeatedly, the blink, the countdown and the retry. Replaced in the tests. */
    interface Clock {
        long now();
        void run(Runnable task);
        ScheduledFuture<?> every(long ms, Runnable task);
        void shutdown();
    }

    private final Display display;
    private final Clock clock;
    private PluginHost host;
    private boolean alive;

    private String timerMode = TIMER_ANY;
    private String alarmMode = ALARM_SET;
    private boolean blink = true;
    private boolean countdown;

    private boolean timersKnown;
    private boolean anyTimer;
    private boolean runningTimer;
    private boolean timerRinging;
    /** When the next running timer ends, in epoch milliseconds, or 0. */
    private long timerEndsAt;
    private int timersRevision;

    private boolean alarmKnown;
    private boolean alarmSet;
    private boolean alarmGoing;
    private boolean alarmRinging;
    private int alarmRevision;

    private ScheduledFuture<?> blinker;
    private boolean blinkPhase = true;
    private ScheduledFuture<?> counter;
    private ScheduledFuture<?> retry;
    /** What was last sent, so an unchanged state is not sent again. Null after a failure. */
    private String sent;
    private String error;

    public EchoDotClockPlugin() {
        this(new Service(), new Threads());
    }

    EchoDotClockPlugin(Display display, Clock clock) {
        this.display = display;
        this.clock = clock;
    }

    @Override public synchronized void start(PluginHost host, Map<String, Object> settings) throws Exception {
        this.host = host;
        if (!display.open(host)) {
            host.status("This plugin is for the Echo Dot with Clock (5th gen) on the LineageOS Kiosk Satellite Edition. This device has no clock display service.", true);
            return;
        }
        alive = true;
        read(settings);
        host.subscribe("timers.state");
        host.subscribe("alarm.state");
        final int timers = timersRevision;
        host.executeCommand("getTimers", Collections.<String, Object>emptyMap(), (ok, data, message) -> {
            synchronized (this) {
                if (!alive || timers != timersRevision) return;
                if (ok && data instanceof Map) timers((Map<?, ?>) data);
                else report(message);
            }
        });
        final int alarm = alarmRevision;
        host.executeCommand("getAlarmState", Collections.<String, Object>emptyMap(), (ok, data, message) -> {
            synchronized (this) {
                if (!alive || alarm != alarmRevision) return;
                if (ok && data instanceof Map) alarm((Map<?, ?>) data);
                else report(message);
            }
        });
        update();
    }

    @Override public synchronized void configure(Map<String, Object> settings) {
        read(settings);
        if (alive) update();
    }

    private void read(Map<String, Object> settings) {
        timerMode = choice(settings.get("timerMark"), TIMER_ANY, TIMER_RUNNING);
        alarmMode = choice(settings.get("alarmMark"), ALARM_SET, ALARM_GOING);
        blink = !Boolean.FALSE.equals(settings.get("blink"));
        countdown = Boolean.TRUE.equals(settings.get("countdown"));
    }

    private static String choice(Object value, String first, String second) {
        if (second.equals(value)) return second;
        if (OFF.equals(value)) return OFF;
        return first;
    }

    @Override public void execute(String command, Map<String, Object> arguments) {
        throw new IllegalArgumentException("Unknown command: " + command);
    }

    @Override public synchronized void onEvent(String event, Map<String, Object> payload) {
        if (!alive) return;
        if ("ks.timers.state".equals(event)) {
            timersRevision++;
            timers(payload);
        } else if ("ks.alarm.state".equals(event)) {
            alarmRevision++;
            alarm(payload);
        }
    }

    private void timers(Map<?, ?> state) {
        boolean any = false, running = false, ringing = false;
        long endsAt = 0;
        Object list = state.get("timers");
        if (list instanceof List) {
            for (Object row : (List<?>) list) {
                if (!(row instanceof Map)) continue;
                Map<?, ?> timer = (Map<?, ?>) row;
                boolean finished = Boolean.TRUE.equals(timer.get("finished"));
                any = true;
                running |= finished || Boolean.TRUE.equals(timer.get("active"));
                ringing |= finished;
                Object end = timer.get("endsAt");
                if (!finished && end instanceof Number) {
                    long value = ((Number) end).longValue();
                    if (endsAt == 0 || value < endsAt) endsAt = value;
                }
            }
        }
        timersKnown = true;
        anyTimer = any;
        runningTimer = running;
        timerRinging = ringing;
        timerEndsAt = endsAt;
        update();
    }

    private void alarm(Map<?, ?> state) {
        Object phase = state.get("phase");
        alarmKnown = true;
        alarmSet = state.get("next") != null || (phase != null && !"idle".equals(phase));
        alarmGoing = phase != null && !"idle".equals(phase);
        alarmRinging = "ringing".equals(phase) || "sunrise".equals(phase);
        update();
    }

    private boolean timerOn() {
        if (!timersKnown || OFF.equals(timerMode)) return false;
        return TIMER_RUNNING.equals(timerMode) ? runningTimer : anyTimer;
    }

    private boolean alarmOn() {
        if (!alarmKnown || OFF.equals(alarmMode)) return false;
        return ALARM_GOING.equals(alarmMode) ? alarmGoing : alarmSet;
    }

    private boolean counting() {
        return countdown && timersKnown && (timerRinging || timerEndsAt != 0);
    }

    /** The text in place of the time: 0:00 while a timer rings, else the time left on the next one, or empty. */
    private String text() {
        if (!counting()) return "";
        return timerRinging ? "0:00" : format((timerEndsAt - clock.now() + 999) / 1000);
    }

    /**
     * 4:05 and 59:59 below an hour, 1:05:00 from there. That is wider than the
     * display's 21 columns, so the daemon scrolls it, and keeps its place as
     * the seconds change.
     */
    static String format(long seconds) {
        long left = Math.max(0, seconds);
        if (left < 3600) return left / 60 + ":" + two(left % 60);
        return left / 3600 + ":" + two(left % 3600 / 60) + ":" + two(left % 60);
    }

    private static String two(long value) { return (value < 10 ? "0" : "") + value; }

    /** Sends the state and starts or stops the blink of a ringing mark and the countdown. */
    private void update() {
        boolean blinking = blink && ((timerOn() && timerRinging) || (alarmOn() && alarmRinging));
        if (blinking && blinker == null) {
            blinkPhase = true;
            blinker = clock.every(BLINK_MS, () -> {
                synchronized (this) {
                    if (blinker == null) return;
                    blinkPhase = !blinkPhase;
                    write();
                }
            });
        } else if (!blinking && blinker != null) {
            blinker.cancel(false);
            blinker = null;
            blinkPhase = true;
        }
        boolean ticking = counting() && !timerRinging;
        if (ticking && counter == null) {
            counter = clock.every(COUNTDOWN_MS, () -> {
                synchronized (this) {
                    if (counter != null) write();
                }
            });
        } else if (!ticking && counter != null) {
            counter.cancel(false);
            counter = null;
        }
        write();
        status();
    }

    private void write() {
        write(false);
    }

    private void write(boolean retrying) {
        boolean timer = timerOn() && (!timerRinging || !blink || blinkPhase);
        boolean alarm = alarmOn() && (!alarmRinging || !blink || blinkPhase);
        send(timer, alarm, text(), retrying);
    }

    /**
     * Sends the state when it changed. While the display cannot be reached
     * only the retry tries, with the state of the moment, so the countdown
     * does not try every second.
     */
    private void send(boolean timer, boolean alarm, String text, boolean retrying) {
        String state = (timer ? "1" : "0") + (alarm ? "1" : "0") + text;
        if (retry != null && !retrying) return;
        if (state.equals(sent) && !retrying) return;
        sent = state;
        clock.run(() -> {
            try {
                display.show(timer, alarm, text);
                synchronized (this) {
                    if (retry != null) { retry.cancel(false); retry = null; }
                    if (error != null && error.startsWith("No connection")) { error = null; status(); }
                }
            } catch (Exception failure) {
                synchronized (this) {
                    if (!alive) return;
                    sent = null;
                    report("No connection to the clock display: " + failure.getMessage());
                    if (retry == null) {
                        retry = clock.every(RETRY_MS, () -> {
                            synchronized (this) {
                                if (alive && retry != null) write(true);
                            }
                        });
                    }
                }
            }
        });
    }

    private void report(String message) {
        error = message == null || message.isEmpty() ? "Kiosk Satellite did not answer" : message;
        status();
    }

    private void status() {
        if (host == null || !alive) return;
        if (error != null) { host.status(error, true); return; }
        host.status("Timer mark " + (timerOn() ? (timerRinging && blink ? "blinks" : "on") : "off")
            + ". Alarm mark " + (alarmOn() ? (alarmRinging && blink ? "blinks" : "on") : "off") + "."
            + (counting() ? " The display shows the timer." : ""), false);
    }

    @Override public synchronized void stop() {
        if (!alive) return;
        alive = false;
        if (blinker != null) { blinker.cancel(false); blinker = null; }
        if (counter != null) { counter.cancel(false); counter = null; }
        if (retry != null) { retry.cancel(false); retry = null; }
        // Closing takes the marks and the text off the display.
        clock.run(display::close);
        clock.shutdown();
    }

    /**
     * The image's ClockDisplayService, over Binder. It only takes calls from
     * the device owner, which Kiosk Satellite is on that image.
     */
    static final class Service implements Display {
        private static final ComponentName COMPONENT =
            new ComponentName("me.jxl.cheesecake.clock", "me.jxl.cheesecake.clock.ClockDisplayService");
        // The image's IClockDisplay.aidl, whose methods keep their order.
        private static final String DESCRIPTOR = "me.jxl.cheesecake.clock.IClockDisplay";
        private static final int SHOW = IBinder.FIRST_CALL_TRANSACTION;
        private static final int CLEAR = IBinder.FIRST_CALL_TRANSACTION + 1;
        private static final long BIND_MS = 5000;

        /** What the service keeps this plugin's marks and text under. It drops them when the token dies. */
        private final IBinder token = new Binder();
        private Context context;
        private Connection connection;

        /** One binding. Android calls it on the main thread. */
        private static final class Connection implements ServiceConnection {
            final CountDownLatch answered = new CountDownLatch(1);
            volatile IBinder service;

            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service = binder;
                answered.countDown();
            }

            @Override public void onServiceDisconnected(ComponentName name) { service = null; }

            @Override public void onNullBinding(ComponentName name) { answered.countDown(); }
        }

        @Override public boolean open(PluginHost host) {
            context = host.applicationContext();
            return context.getPackageManager().resolveService(new Intent().setComponent(COMPONENT), 0) != null;
        }

        @Override public void show(boolean timer, boolean alarm, String text) throws Exception {
            try {
                IBinder service = service();
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeStrongBinder(token);
                    data.writeInt(timer ? 1 : 0);
                    data.writeInt(alarm ? 1 : 0);
                    data.writeString(text);
                    service.transact(SHOW, data, reply, 0);
                    reply.readException();
                    if (reply.readInt() == 0) throw new IOException("cheesecake-clockd is not running");
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            } catch (Exception failure) {
                // The next try binds again.
                unbind();
                throw failure;
            }
        }

        private IBinder service() throws Exception {
            if (connection == null) {
                Connection next = new Connection();
                connection = next;
                if (!context.bindService(new Intent().setComponent(COMPONENT), next, Context.BIND_AUTO_CREATE)) {
                    throw new IOException("the service did not start");
                }
                if (!next.answered.await(BIND_MS, TimeUnit.MILLISECONDS)) throw new IOException("the service did not answer");
            }
            IBinder service = connection.service;
            if (service == null) throw new IOException("the service stopped");
            return service;
        }

        @Override public void close() {
            IBinder service = connection == null ? null : connection.service;
            if (service != null) {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeStrongBinder(token);
                    service.transact(CLEAR, data, reply, 0);
                    reply.readException();
                } catch (Exception ignored) {
                    // Unbinding clears it too.
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
            unbind();
        }

        private void unbind() {
            if (connection == null) return;
            try { context.unbindService(connection); } catch (RuntimeException ignored) {}
            connection = null;
        }
    }

    /** One thread for the service, the blink, the countdown and the retry, in order. */
    static final class Threads implements Clock {
        private ScheduledExecutorService executor;

        private synchronized ScheduledExecutorService executor() {
            if (executor == null) {
                executor = Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "echo-dot-clock");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return executor;
        }

        @Override public long now() { return System.currentTimeMillis(); }

        @Override public void run(Runnable task) { executor().execute(task); }

        @Override public ScheduledFuture<?> every(long ms, Runnable task) {
            return executor().scheduleAtFixedRate(task, ms, ms, TimeUnit.MILLISECONDS);
        }

        @Override public synchronized void shutdown() {
            // Let the last write and the close finish, then end the thread.
            if (executor != null) executor.shutdown();
            executor = null;
        }
    }
}
