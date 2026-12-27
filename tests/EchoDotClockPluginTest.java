// SPDX-License-Identifier: Apache-2.0
package me.meiser79.echodotclock;

import java.util.*;
import java.util.concurrent.*;
import me.jxl.kiosk.plugins.PluginHost;

public final class EchoDotClockPluginTest {
    static final class Host implements PluginHost {
        final Set<String> subscriptions = new HashSet<>();
        final Map<String, CommandCallback> reads = new HashMap<>();
        String status;
        boolean error;
        public void executeCommand(String command, Map<String, Object> arguments, CommandCallback callback) { reads.put(command, callback); }
        public void subscribe(String event) { subscriptions.add(event); }
        public void unsubscribe(String event) { subscriptions.remove(event); }
        public void status(String message, boolean error) { status = message; this.error = error; }
        public void showWindow(String title, String message, String button) {}
        public void hideWindow() {}
        public void log(String message) {}
    }

    /** What the display shows of what the plugin sent. */
    static class Display implements EchoDotClockPlugin.Display {
        final List<String> sets = new ArrayList<>();
        boolean present = true;
        boolean refuse;
        boolean connected;
        int tries;
        String timer, alarm, text;
        public boolean open(PluginHost host) { return present; }
        public void show(boolean timer, boolean alarm, String text) throws Exception {
            tries++;
            if (refuse) throw new Exception("The service stopped");
            connected = true;
            sets.add(timer + " " + alarm + " " + text);
            this.timer = timer ? "1" : "0";
            this.alarm = alarm ? "1" : "0";
            this.text = text;
        }
        /** The service drops what the plugin sent. */
        public void close() { connected = false; timer = "0"; alarm = "0"; text = ""; }
        String timer() { return timer; }
        String alarm() { return alarm; }
        String text() { return text; }
    }

    /** Runs tasks at once, and the blink and the countdown when the test ticks them. */
    static final class Clock implements EchoDotClockPlugin.Clock {
        Runnable blink, count, retry;
        long now = 1_800_000_000_000L;
        boolean shut;
        public long now() { return now; }
        public void run(Runnable task) { task.run(); }
        public ScheduledFuture<?> every(long ms, Runnable task) {
            final long kind = ms;
            if (kind == EchoDotClockPlugin.COUNTDOWN_MS) count = task;
            else if (kind == EchoDotClockPlugin.RETRY_MS) retry = task;
            else blink = task;
            return new ScheduledFuture<Object>() {
                Runnable mine() { return kind == EchoDotClockPlugin.COUNTDOWN_MS ? count : kind == EchoDotClockPlugin.RETRY_MS ? retry : blink; }
                public long getDelay(TimeUnit unit) { return 0; }
                public int compareTo(Delayed other) { return 0; }
                public boolean cancel(boolean interrupt) {
                    if (kind == EchoDotClockPlugin.COUNTDOWN_MS) count = null;
                    else if (kind == EchoDotClockPlugin.RETRY_MS) retry = null;
                    else blink = null;
                    return true;
                }
                public boolean isCancelled() { return mine() == null; }
                public boolean isDone() { return mine() == null; }
                public Object get() { return null; }
                public Object get(long timeout, TimeUnit unit) { return null; }
            };
        }
        public void shutdown() { shut = true; }
        void tick() { if (blink != null) blink.run(); }
        void pass(long ms) { now += ms; if (count != null) count.run(); }
        void again() { if (retry != null) retry.run(); }
    }

    static Map<String, Object> timer(boolean active, boolean finished) {
        Map<String, Object> value = new HashMap<>();
        value.put("id", "t1"); value.put("name", ""); value.put("active", active); value.put("finished", finished);
        return value;
    }

    static Map<String, Object> running(long endsAt) {
        Map<String, Object> value = timer(true, false);
        value.put("endsAt", endsAt);
        return value;
    }

    @SafeVarargs
    static Map<String, Object> timers(Map<String, Object>... rows) {
        return Collections.<String, Object>singletonMap("timers", Arrays.asList(rows));
    }

    static Map<String, Object> alarm(String phase, String next) {
        Map<String, Object> value = new HashMap<>();
        value.put("phase", phase); value.put("next", next);
        return value;
    }

    static Map<String, Object> settings(String timer, String alarm, boolean blink) {
        Map<String, Object> value = new HashMap<>();
        value.put("timerMark", timer); value.put("alarmMark", alarm); value.put("blink", blink);
        return value;
    }

    static final Map<String, Object> DEFAULTS = Collections.emptyMap();

    public static void main(String[] args) throws Exception {
        otherDevice();
        timersAndAlarms();
        readsLoseToEvents();
        blinkWhileRinging();
        settingsChangeTheMarks();
        unchangedValuesAreNotSetAgain();
        lostDisplayIsRetried();
        countdownFormat();
        countdownOnTheDisplay();
        countdownOffSendsNoText();
        lostDisplayIsNotTriedEveryTick();
        System.out.println("EchoDotClockPluginTest passed");
    }

    static void otherDevice() throws Exception {
        Host host = new Host();
        Display props = new Display();
        props.present = false;
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, new Clock());
        plugin.start(host, DEFAULTS);
        assert host.error && host.status.contains("no clock display service") : host.status;
        assert host.subscriptions.isEmpty();
        assert props.sets.isEmpty();
        plugin.onEvent("ks.timers.state", timers(timer(true, false)));
        assert props.sets.isEmpty();
        plugin.stop();
        assert props.sets.isEmpty();
    }

    static void timersAndAlarms() throws Exception {
        Host host = new Host();
        Display props = new Display();
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        plugin.start(host, DEFAULTS);
        assert host.subscriptions.equals(new HashSet<>(Arrays.asList("timers.state", "alarm.state")));
        assert "0".equals(props.timer()) && "0".equals(props.alarm());

        host.reads.get("getTimers").onResult(true, timers(), null);
        host.reads.get("getAlarmState").onResult(true, alarm("idle", "2026-12-28T06:30:00Z"), null);
        assert "0".equals(props.timer());
        assert "1".equals(props.alarm()) : "a set alarm lights the mark";

        plugin.onEvent("ks.timers.state", timers(timer(true, false)));
        assert "1".equals(props.timer());
        plugin.onEvent("ks.timers.state", timers(timer(false, false)));
        assert "1".equals(props.timer()) : "a paused timer keeps the mark by default";
        plugin.onEvent("ks.timers.state", timers());
        assert "0".equals(props.timer());
        plugin.onEvent("ks.alarm.state", alarm("idle", null));
        assert "0".equals(props.alarm());
        assert "Timer mark off. Alarm mark off.".equals(host.status) : host.status;

        plugin.onEvent("ks.timers.state", timers(timer(true, false)));
        assert "1".equals(props.timer());
        plugin.stop();
        assert !props.connected && "0".equals(props.timer()) && "0".equals(props.alarm()) : "stop closes, which turns both marks off";
        assert clock.shut;
        plugin.onEvent("ks.timers.state", timers(timer(true, false)));
        assert "0".equals(props.timer()) : "no writes after stop";
    }

    static void readsLoseToEvents() throws Exception {
        Host host = new Host();
        Display props = new Display();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, new Clock());
        plugin.start(host, DEFAULTS);
        plugin.onEvent("ks.timers.state", timers());
        host.reads.get("getTimers").onResult(true, timers(timer(true, false)), null);
        assert "0".equals(props.timer()) : "an older read does not undo an event";
    }

    static void blinkWhileRinging() throws Exception {
        Host host = new Host();
        Display props = new Display();
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        plugin.start(host, DEFAULTS);
        plugin.onEvent("ks.timers.state", timers(timer(false, true)));
        assert "1".equals(props.timer()) && clock.blink != null;
        assert host.status.startsWith("Timer mark blinks") : host.status;
        clock.tick();
        assert "0".equals(props.timer());
        clock.tick();
        assert "1".equals(props.timer());
        clock.tick();
        plugin.onEvent("ks.timers.state", timers());
        assert "0".equals(props.timer()) && clock.blink == null;

        plugin.onEvent("ks.alarm.state", alarm("ringing", null));
        assert "1".equals(props.alarm()) && clock.blink != null;
        clock.tick();
        assert "0".equals(props.alarm());
        plugin.onEvent("ks.alarm.state", alarm("snoozed", "2026-12-28T06:39:00Z"));
        assert "1".equals(props.alarm()) && clock.blink == null : "a snoozed alarm shows a steady mark";

        plugin.configure(settings(null, null, false));
        plugin.onEvent("ks.alarm.state", alarm("ringing", null));
        assert "1".equals(props.alarm()) && clock.blink == null : "no blink when turned off";
    }

    static void settingsChangeTheMarks() throws Exception {
        Host host = new Host();
        Display props = new Display();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, new Clock());
        plugin.start(host, settings(EchoDotClockPlugin.TIMER_RUNNING, EchoDotClockPlugin.ALARM_GOING, true));
        plugin.onEvent("ks.timers.state", timers(timer(false, false)));
        assert "0".equals(props.timer()) : "a paused timer is off with the running choice";
        plugin.onEvent("ks.alarm.state", alarm("idle", "2026-12-28T06:30:00Z"));
        assert "0".equals(props.alarm()) : "a set alarm is off with the going choice";
        plugin.onEvent("ks.alarm.state", alarm("snoozed", "2026-12-28T06:39:00Z"));
        assert "1".equals(props.alarm());

        plugin.configure(settings(EchoDotClockPlugin.TIMER_ANY, EchoDotClockPlugin.OFF, true));
        assert "1".equals(props.timer()) && "0".equals(props.alarm());
        plugin.configure(settings("Something old", "Something old", true));
        assert "1".equals(props.timer()) && "1".equals(props.alarm()) : "unknown choices take the defaults";
    }

    static void unchangedValuesAreNotSetAgain() throws Exception {
        Host host = new Host();
        Display props = new Display();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, new Clock());
        plugin.start(host, DEFAULTS);
        int before = props.sets.size();
        plugin.onEvent("ks.timers.state", timers());
        plugin.onEvent("ks.alarm.state", alarm("idle", null));
        assert props.sets.size() == before : props.sets;
    }

    static void lostDisplayIsRetried() throws Exception {
        Host host = new Host();
        Display props = new Display();
        props.refuse = true;
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        plugin.start(host, DEFAULTS);
        assert host.error && host.status.contains("The service stopped") : host.status;
        assert clock.retry != null;
        props.refuse = false;
        int tries = props.tries;
        plugin.onEvent("ks.timers.state", timers(timer(true, false)));
        assert props.tries == tries : "only the retry tries a lost display";
        clock.again();
        assert !host.error : "a send that works clears the error";
        assert clock.retry == null;
        assert "1".equals(props.timer()) && "0".equals(props.alarm()) : "the retry sends the state of the moment";
    }

    static void countdownFormat() {
        String[] expected = {"0:00", "0:00", "0:09", "4:05", "59:59", "1:00:00", "1:05:59", "99:59:59", "100:00:00"};
        long[] seconds = {-3, 0, 9, 245, 3599, 3600, 3959, 359999, 360000};
        for (int i = 0; i < seconds.length; i++) {
            assert expected[i].equals(EchoDotClockPlugin.format(seconds[i])) : seconds[i] + " " + EchoDotClockPlugin.format(seconds[i]);
        }
    }

    static void countdownOnTheDisplay() throws Exception {
        Host host = new Host();
        Display props = new Display();
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        Map<String, Object> on = settings(EchoDotClockPlugin.OFF, null, true);
        on.put("countdown", true);
        plugin.start(host, on);
        assert "".equals(props.text()) && clock.count == null;

        long end = clock.now + 300_000;
        plugin.onEvent("ks.timers.state", timers(running(end + 60_000), running(end)));
        assert "5:00".equals(props.text()) : "the timer that ends first: " + props.text();
        assert "0".equals(props.timer()) : "the countdown does not need the mark";
        int before = props.sets.size();
        clock.pass(250);
        assert props.sets.size() == before : "one set a second";
        clock.pass(750);
        assert "4:59".equals(props.text()) : props.text();
        clock.pass(400_000);
        assert "0:00".equals(props.text()) : "never below zero";

        plugin.onEvent("ks.timers.state", timers(running(end + 600_000), timer(false, true)));
        assert "0:00".equals(props.text()) && clock.count == null : "a ringing timer comes first";
        plugin.onEvent("ks.timers.state", timers(timer(false, false)));
        assert "".equals(props.text()) && clock.count == null : "a paused timer gives the time back";

        plugin.onEvent("ks.timers.state", timers(running(clock.now + 10_000)));
        assert "0:10".equals(props.text());
        plugin.configure(DEFAULTS);
        assert "".equals(props.text()) && clock.count == null : "turning it off gives the time back";
        plugin.configure(on);
        assert "0:10".equals(props.text());
        plugin.stop();
        assert "".equals(props.text()) && clock.count == null : "stop gives the time back";
    }

    static void countdownOffSendsNoText() throws Exception {
        Display props = new Display();
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        plugin.start(new Host(), DEFAULTS);
        plugin.onEvent("ks.timers.state", timers(running(clock.now + 10_000)));
        assert "".equals(props.text()) && clock.count == null : "the display shows the time";
    }

    static void lostDisplayIsNotTriedEveryTick() throws Exception {
        Display props = new Display();
        Clock clock = new Clock();
        EchoDotClockPlugin plugin = new EchoDotClockPlugin(props, clock);
        plugin.start(new Host(), Collections.<String, Object>singletonMap("countdown", true));
        props.refuse = true;
        plugin.onEvent("ks.timers.state", timers(running(clock.now + 10_000)));
        int before = props.tries;
        clock.pass(1000);
        clock.pass(1000);
        assert props.tries == before : "the countdown does not try a lost display";
        props.refuse = false;
        clock.again();
        assert "0:08".equals(props.text()) : "the retry sends the second of the moment: " + props.text();
        clock.pass(1000);
        assert "0:07".equals(props.text()) : props.text();
    }
}
