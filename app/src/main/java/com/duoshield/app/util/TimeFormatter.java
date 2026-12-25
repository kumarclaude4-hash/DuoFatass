package com.duoshield.app.util;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Allocation-light timestamp formatter for conversation lists and chat bubbles.
 *
 * <p>Uses {@link ThreadLocal} scratch {@link Calendar}, {@link Date}, and locale/timezone-keyed
 * {@link SimpleDateFormat} instances so RecyclerView scrolling on budget Cortex-A53 devices
 * (e.g. Poco C51) does not allocate ICU formatters per visible row.
 */
public class TimeFormatter {

    private static final class Scratch {
        Locale locale;
        TimeZone tz;
        Calendar now;
        Calendar then;
        Calendar weekAgo;
        final Date date = new Date();
        SimpleDateFormat hhmm;
        SimpleDateFormat eee;
        SimpleDateFormat dMmm;
        SimpleDateFormat full;

        void ensureCurrent() {
            Locale curLocale = Locale.getDefault();
            TimeZone curTz = TimeZone.getDefault();
            if (hhmm == null || !curLocale.equals(locale) || !curTz.equals(tz)) {
                locale = curLocale;
                tz = curTz;
                now = Calendar.getInstance(curTz, curLocale);
                then = Calendar.getInstance(curTz, curLocale);
                weekAgo = Calendar.getInstance(curTz, curLocale);
                hhmm = new SimpleDateFormat("HH:mm", curLocale);
                hhmm.setTimeZone(curTz);
                eee = new SimpleDateFormat("EEE", curLocale);
                eee.setTimeZone(curTz);
                dMmm = new SimpleDateFormat("d MMM", curLocale);
                dMmm.setTimeZone(curTz);
                full = new SimpleDateFormat("d MMM yyyy, HH:mm", curLocale);
                full.setTimeZone(curTz);
            }
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    public static String formatTimeOnly(long epochMs) {
        if (epochMs <= 0) return "";
        Scratch s = SCRATCH.get();
        s.ensureCurrent();
        s.date.setTime(epochMs);
        return s.hhmm.format(s.date);
    }

    public static String format(long epochMs) {
        if (epochMs <= 0) return "";
        Scratch s = SCRATCH.get();
        s.ensureCurrent();
        long nowMs = System.currentTimeMillis();
        s.date.setTime(epochMs);
        s.now.setTimeInMillis(nowMs);
        s.then.setTimeInMillis(epochMs);

        if (isSameDay(s.now, s.then)) return s.hhmm.format(s.date);
        s.now.add(Calendar.DAY_OF_YEAR, -1);
        if (isSameDay(s.now, s.then)) return "Yesterday";
        s.weekAgo.setTimeInMillis(nowMs);
        s.weekAgo.add(Calendar.DAY_OF_YEAR, -7);
        if (s.then.after(s.weekAgo)) return s.eee.format(s.date);
        return s.dMmm.format(s.date);
    }

    public static String formatFull(long epochMs) {
        if (epochMs <= 0) return "";
        Scratch s = SCRATCH.get();
        s.ensureCurrent();
        s.date.setTime(epochMs);
        return s.full.format(s.date);
    }

    private static boolean isSameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
            && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }
}
