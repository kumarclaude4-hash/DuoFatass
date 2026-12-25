package com.duoshield.app.util;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Allocation-light chat date-header helper using {@link ThreadLocal} scratch
 * {@link Calendar} and locale/timezone-keyed {@link SimpleDateFormat} instances.
 */
public class DateHeaderHelper {

    private static final class Scratch {
        Locale locale;
        TimeZone tz;
        Calendar a;
        Calendar b;
        final Date date = new Date();
        SimpleDateFormat dayName;
        SimpleDateFormat fullDate;

        void ensureCurrent() {
            Locale curLocale = Locale.getDefault();
            TimeZone curTz = TimeZone.getDefault();
            if (dayName == null || !curLocale.equals(locale) || !curTz.equals(tz)) {
                locale = curLocale;
                tz = curTz;
                a = Calendar.getInstance(curTz, curLocale);
                b = Calendar.getInstance(curTz, curLocale);
                dayName = new SimpleDateFormat("EEEE", curLocale);
                dayName.setTimeZone(curTz);
                fullDate = new SimpleDateFormat("d MMM yyyy", curLocale);
                fullDate.setTimeZone(curTz);
            }
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    public static String getLabel(long epochMs) {
        Scratch s = SCRATCH.get();
        s.ensureCurrent();
        long nowMs = System.currentTimeMillis();
        s.a.setTimeInMillis(nowMs);
        s.b.setTimeInMillis(epochMs);

        if (isSameDay(s.a, s.b)) return "Today";
        s.a.add(Calendar.DAY_OF_YEAR, -1);
        if (isSameDay(s.a, s.b)) return "Yesterday";

        s.a.setTimeInMillis(nowMs);
        s.a.add(Calendar.DAY_OF_YEAR, -6);
        s.date.setTime(epochMs);
        if (s.b.after(s.a)) return s.dayName.format(s.date);
        return s.fullDate.format(s.date);
    }

    public static boolean needsHeader(long prev, long current) {
        if (prev <= 0) return true;
        Scratch s = SCRATCH.get();
        s.ensureCurrent();
        s.a.setTimeInMillis(prev);
        s.b.setTimeInMillis(current);
        return !isSameDay(s.a, s.b);
    }

    private static boolean isSameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
            && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }
}
