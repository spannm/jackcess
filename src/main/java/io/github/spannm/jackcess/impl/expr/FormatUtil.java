/*
 * Copyright (c) 2016 James Ahlborn
 * Copyright (c) 2024 Markus Spann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.spannm.jackcess.impl.expr;

import io.github.spannm.jackcess.expr.EvalContext;
import io.github.spannm.jackcess.expr.EvalException;
import io.github.spannm.jackcess.expr.NumericConfig;
import io.github.spannm.jackcess.expr.TemporalConfig;
import io.github.spannm.jackcess.expr.Value;
import io.github.spannm.jackcess.impl.SimpleCache;
import io.github.spannm.jackcess.impl.expr.ExpressionTokenizer.ExprBuf;
import io.github.spannm.jackcess.util.StringUtil;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalField;
import java.time.temporal.WeekFields;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

@SuppressWarnings("PMD.FieldDeclarationsShouldBeAtStartOfClass")
public final class FormatUtil {
    public enum NumPatternType {
        GENERAL,
        CURRENCY {
            @Override
            protected void appendPrefix(StringBuilder fmt) {
                fmt.append('\u00A4');
            }

            @Override
            protected boolean useParensForNegatives(NumericConfig cfg) {
                return cfg.useParensForCurrencyNegatives();
            }
        },
        EURO {
            @Override
            protected void appendPrefix(StringBuilder fmt) {
                fmt.append('\u20AC');
            }

            @Override
            protected boolean useParensForNegatives(NumericConfig cfg) {
                return cfg.useParensForCurrencyNegatives();
            }
        },
        PERCENT {
            @Override
            protected void appendSuffix(StringBuilder fmt) {
                fmt.append('%');
            }
        },
        SCIENTIFIC {
            @Override
            protected void appendSuffix(StringBuilder fmt) {
                fmt.append("E0");
            }
        };

        protected void appendPrefix(StringBuilder fmt) {
            // no-op: default hook, overridden only by notations needing a prefix (e.g. EURO)
        }

        protected void appendSuffix(StringBuilder fmt) {
            // no-op: default hook, overridden only by notations needing a suffix (e.g. PERCENT, SCIENTIFIC)
        }

        protected boolean useParensForNegatives(NumericConfig cfg) {
            return cfg.useParensForNegatives();
        }
    }

    private enum TextCase {
        NONE,
        UPPER {
            @Override
            public char apply(char c) {
                return Character.toUpperCase(c);
            }
        },
        LOWER {
            @Override
            public char apply(char c) {
                return Character.toLowerCase(c);
            }
        };

        public char apply(char c) {
            return c;
        }
    }

    private static final Map<String, Fmt> PREDEF_FMTS = new HashMap<>();

    static {
        putPredefFormat("General Date", args -> ValueSupport.toValue(args.coerceToDateTimeValue().getAsString()));
        putPredefFormat("Long Date", new PredefDateFmt(TemporalConfig.Type.LONG_DATE));
        putPredefFormat("Medium Date", new PredefDateFmt(TemporalConfig.Type.MEDIUM_DATE));
        putPredefFormat("Short Date", new PredefDateFmt(TemporalConfig.Type.SHORT_DATE));
        putPredefFormat("Long Time", new PredefDateFmt(TemporalConfig.Type.LONG_TIME));
        putPredefFormat("Medium Time", new PredefDateFmt(TemporalConfig.Type.MEDIUM_TIME));
        putPredefFormat("Short Time", new PredefDateFmt(TemporalConfig.Type.SHORT_TIME));

        putPredefFormat("General Number", args -> ValueSupport.toValue(args.coerceToNumberValue().getAsString()));
        putPredefFormat("Currency", new PredefNumberFmt(NumericConfig.Type.CURRENCY));
        putPredefFormat("Euro", new PredefNumberFmt(NumericConfig.Type.EURO));
        putPredefFormat("Fixed", new PredefNumberFmt(NumericConfig.Type.FIXED));
        putPredefFormat("Standard", new PredefNumberFmt(NumericConfig.Type.STANDARD));
        putPredefFormat("Percent", new PredefNumberFmt(NumericConfig.Type.PERCENT));
        putPredefFormat("Scientific", new ScientificPredefNumberFmt());

        putPredefFormat("True/False", new PredefBoolFmt("True", "False"));
        putPredefFormat("Yes/No", new PredefBoolFmt("Yes", "No"));
        putPredefFormat("On/Off", new PredefBoolFmt("On", "Off"));
    }

    private static final Fmt    NULL_FMT             = args -> ValueSupport.EMPTY_STR_VAL;
    private static final Fmt    DUMMY_FMT            = Args::getNonNullExpr;

    private static final char   QUOTE_CHAR           = '"';
    private static final char   ESCAPE_CHAR          = '\\';
    private static final char   LEFT_ALIGN_CHAR      = '!';
    private static final char   START_COLOR_CHAR     = '[';
    private static final char   END_COLOR_CHAR       = ']';
    private static final char   CHOICE_SEP_CHAR      = ';';
    // this only seems to be useful if you have fixed length string fields which
    // isn't a normal thing in ms access
    private static final char   FILL_ESCAPE_CHAR     = '*';
    private static final char   REQ_PLACEHOLDER_CHAR = '@';
    private static final char   OPT_PLACEHOLDER_CHAR = '&';
    private static final char   TO_UPPER_CHAR        = '>';
    private static final char   TO_LOWER_CHAR        = '<';
    private static final char   DT_LIT_COLON_CHAR    = ':';
    private static final char   DT_LIT_SLASH_CHAR    = '/';
    private static final char   SINGLE_QUOTE_CHAR    = '\'';
    private static final char   EXP_E_UC_CHAR        = 'E';
    private static final char   EXP_E_LC_CHAR        = 'e';
    private static final char   PLUS_CHAR            = '+';
    private static final char   MINUS_CHAR           = '-';
    private static final char   REQ_DIGIT_CHAR       = '0';
    private static final int    NO_CHAR              = -1;

    private static final byte   FCT_UNKNOWN          = 0;
    private static final byte   FCT_LITERAL          = 1;
    private static final byte   FCT_GENERAL          = 2;
    private static final byte   FCT_DATE             = 3;
    private static final byte   FCT_NUMBER           = 4;
    private static final byte   FCT_TEXT             = 5;

    private static final byte[] FORMAT_CODE_TYPES    = new byte[127];
    static {
        setFormatCodeTypes(" $+-()", FCT_LITERAL);
        setFormatCodeTypes("\"!*\\[];", FCT_GENERAL);
        setFormatCodeTypes(":/cdwmqyhnstampmAMPM", FCT_DATE);
        setFormatCodeTypes(".,0#%Ee", FCT_NUMBER);
        setFormatCodeTypes("@&<>", FCT_TEXT);
    }

    @FunctionalInterface
    interface Fmt {
        Value format(Args args);
    }

    @FunctionalInterface
    interface DateFormatBuilder {
        void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtType);
    }

    private static final DateFormatBuilder PARTIAL_PREFIX = (dtfb, args, hasAmPm, dtType) -> {
        throw new UnsupportedOperationException();
    };

    private static final Map<String, DateFormatBuilder> DATE_FMT_BUILDERS = new HashMap<>();

    static {
        DATE_FMT_BUILDERS.put("c", (dtfb, args, hasAmPm, dtType) -> dtfb.append(ValueSupport.getDateFormatForType(args.ctx, dtType)));
        DATE_FMT_BUILDERS.put("d", new SimpleDFB("d"));
        DATE_FMT_BUILDERS.put("dd", new SimpleDFB("dd"));
        DATE_FMT_BUILDERS.put("ddd", new SimpleDFB("eee"));
        DATE_FMT_BUILDERS.put("dddd", new SimpleDFB("eeee"));
        DATE_FMT_BUILDERS.put("ddddd", new PredefDFB(TemporalConfig.Type.SHORT_DATE));
        DATE_FMT_BUILDERS.put("dddddd", new PredefDFB(TemporalConfig.Type.LONG_DATE));
        DATE_FMT_BUILDERS.put("w", new WeekBasedDFB() {
            @Override
            protected TemporalField getField(WeekFields weekFields) {
                return weekFields.dayOfWeek();
            }
        });
        DATE_FMT_BUILDERS.put("ww", new WeekBasedDFB() {
            @Override
            protected TemporalField getField(WeekFields weekFields) {
                return weekFields.weekOfWeekBasedYear();
            }
        });
        DATE_FMT_BUILDERS.put("m", new SimpleDFB("L"));
        DATE_FMT_BUILDERS.put("mm", new SimpleDFB("LL"));
        DATE_FMT_BUILDERS.put("mmm", new SimpleDFB("MMM"));
        DATE_FMT_BUILDERS.put("mmmm", new SimpleDFB("MMMM"));
        DATE_FMT_BUILDERS.put("q", new SimpleDFB("Q"));
        DATE_FMT_BUILDERS.put("y", new SimpleDFB("D"));
        DATE_FMT_BUILDERS.put("yy", new SimpleDFB("yy"));
        DATE_FMT_BUILDERS.put("yyyy", new SimpleDFB("yyyy"));
        DATE_FMT_BUILDERS.put("h", new HourlyDFB("h", "H"));
        DATE_FMT_BUILDERS.put("hh", new HourlyDFB("hh", "HH"));
        DATE_FMT_BUILDERS.put("n", new SimpleDFB("m"));
        DATE_FMT_BUILDERS.put("nn", new SimpleDFB("mm"));
        DATE_FMT_BUILDERS.put("s", new SimpleDFB("s"));
        DATE_FMT_BUILDERS.put("ss", new SimpleDFB("ss"));
        DATE_FMT_BUILDERS.put("ttttt", new PredefDFB(TemporalConfig.Type.LONG_TIME));
        DATE_FMT_BUILDERS.put("AM/PM", new AmPmDFB("AM", "PM"));
        DATE_FMT_BUILDERS.put("am/pm", new AmPmDFB("am", "pm"));
        DATE_FMT_BUILDERS.put("A/P", new AmPmDFB("A", "P"));
        DATE_FMT_BUILDERS.put("a/p", new AmPmDFB("a", "p"));
        DATE_FMT_BUILDERS.put("AMPM", (dtfb, args, hasAmPm, dtType) -> {
            String[] amPmStrs = args.ctx.getTemporalConfig().getAmPmStrings();
            new AmPmDFB(amPmStrs[0], amPmStrs[1]).build(dtfb, args, hasAmPm, dtType);
        });
        fillInPartialPrefixes();
    }

    private static final int                            NF_POS_IDX   = 0;
    private static final int                            NF_NEG_IDX   = 1;
    private static final int                            NF_ZERO_IDX  = 2;
    private static final int                            NF_NULL_IDX  = 3;
    private static final int                            NUM_NF_FMTS  = 4;

    private static final NumberFormatter.NotationType[] NO_EXP_TYPES = new NumberFormatter.NotationType[NUM_NF_FMTS];
    private static final boolean[]                      NO_FMT_TYPES = new boolean[NUM_NF_FMTS];

    private static final class Args {
        private final EvalContext ctx;
        private Value             expr;
        private final int         firstDay;
        private final int         firstWeekType;

        private Args(EvalContext ctx, Value expr, int firstDay, int firstWeekType) {
            this.ctx = ctx;
            this.expr = expr;
            this.firstDay = firstDay;
            this.firstWeekType = firstWeekType;
        }

        public Args withExpr(Value newExpr) {
            expr = newExpr;
            return this;
        }

        public Value getNonNullExpr() {
            return expr.isNull() ? ValueSupport.EMPTY_STR_VAL : expr;
        }

        public boolean isNullOrEmptyString() {
            return expr.isNull() || (expr.getType().isString() && getAsString().isEmpty());
        }

        public boolean maybeCoerceToEmptyString() {
            if (isNullOrEmptyString()) {
                // ensure that we have a non-null value when formatting (null acts
                // like empty string)
                expr = ValueSupport.EMPTY_STR_VAL;
                return true;
            }
            return false;
        }

        public Args coerceToDateTimeValue() {
            if (!expr.getType().isTemporal()) {

                // format coerces boolean strings to numbers
                if (expr.getType().isString()) {
                    Value boolExpr = maybeGetStringAsBooleanValue();
                    if (boolExpr != null) {
                        expr = boolExpr;
                    }
                }

                // StringValue already handles most String -> Number -> Date/Time, so
                // most other convertions work here (and failures are thrown so that
                // default handling kicks in)
                expr = expr.getAsDateTimeValue(ctx);
            }
            return this;
        }

        public Args coerceToNumberValue() {
            if (!expr.getType().isNumeric()) {
                if (expr.getType().isString()) {

                    // format coerces "true"/"false" to boolean values
                    Value boolExpr = maybeGetStringAsBooleanValue();
                    if (boolExpr != null) {
                        expr = boolExpr;
                    } else {
                        BigDecimal bd = DefaultFunctions.maybeGetAsBigDecimal(ctx, expr);
                        if (bd != null) {
                            expr = ValueSupport.toValue(bd);
                        } else {
                            // convert to date to number. this doesn't happen as part of the
                            // default value coercion behavior, but the format method tries
                            // harder
                            Value maybe = DefaultFunctions.maybeGetAsDateTimeValue(ctx, expr);
                            if (maybe != null) {
                                expr = ValueSupport.toValue(maybe.getAsDouble(ctx));
                            } else {
                                // string which can't be converted to number force failure
                                // here so default formatting will kick in
                                throw new EvalException("invalid number value");
                            }
                        }
                    }
                } else {
                    // convert date to number
                    expr = ValueSupport.toValue(expr.getAsDouble(ctx));
                }
            }
            return this;
        }

        private Value maybeGetStringAsBooleanValue() {
            // format coerces "true"/"false" to boolean values
            String val = getAsString();
            if ("true".equalsIgnoreCase(val)) {
                return ValueSupport.TRUE_VAL;
            }
            if ("false".equalsIgnoreCase(val)) {
                return ValueSupport.FALSE_VAL;
            }
            return null;
        }

        public BigDecimal getAsBigDecimal() {
            coerceToNumberValue();
            return expr.getAsBigDecimal(ctx);
        }

        public LocalDateTime getAsLocalDateTime() {
            coerceToDateTimeValue();
            return expr.getAsLocalDateTime(ctx);
        }

        public boolean getAsBoolean() {
            // even though string values have a "boolean" value, for formatting,
            // strings which don't convert to valid boolean/number/date are just
            // returned as is. so we use coerceToNumberValue to force the exception
            // to be thrown which results in the "default" formatting behavior.
            coerceToNumberValue();
            return expr.getAsBoolean(ctx);
        }

        public String getAsString() {
            return expr.getAsString(ctx);
        }

        public Value format(Fmt fmt) {
            Value origExpr = expr;
            try {
                return fmt.format(this);
            } catch (EvalException _ex) {
                // values which cannot be formatted as the target type are just
                // returned "as is"
                return origExpr;
            }
        }
    }

    private FormatUtil() {
    }

    /**
     * Utility for leveraging format support outside of expression evaluation.
     */
    public static final class StandaloneFormatter {
        private final Fmt  mfmt;
        private final Args margs;

        private StandaloneFormatter(Fmt _fmt, Args _args) {
            mfmt = _fmt;
            margs = _args;
        }

        public Value format(Value _expr) {
            return margs.withExpr(_expr).format(mfmt);
        }
    }

    public static Value format(EvalContext _ctx, Value _expr, String _fmtStr, int _firstDay, int _firstWeekType) {
        Args args = new Args(_ctx, _expr, _firstDay, _firstWeekType);
        return args.format(createFormat(args, _fmtStr));
    }

    public static StandaloneFormatter createStandaloneFormatter(EvalContext ctx, String fmtStr, int firstDay, int firstWeekType) {
        Args args = new Args(ctx, null, firstDay, firstWeekType);
        Fmt fmt = createFormat(args, fmtStr);
        return new StandaloneFormatter(fmt, args);
    }

    /**
     * Key under which the custom format cache is stored in the current {@link EvalContext}'s {@code Bindings}. Namespaced to avoid colliding with bindings set by custom
     * {@link Function} implementations.
     */
    private static final String CUSTOM_FMT_CACHE_KEY  = "io.github.spannm.jackcess.impl.expr.FormatUtil#customFmtCache";
    private static final int    CUSTOM_FMT_CACHE_SIZE = 50;

    private static Fmt createFormat(Args args, String fmtStr) {
        Fmt predefFmt = PREDEF_FMTS.get(fmtStr);
        if (predefFmt != null) {
            return predefFmt;
        }

        if (StringUtil.isEmpty(fmtStr)) {
            return DUMMY_FMT;
        }

        // custom formats bake locale-specific state (date/number symbols) into
        // the parsed Fmt, so cache entries are keyed on the format string plus
        // the identity of the temporal/numeric config that was active at parse
        // time; a context whose config is swapped out (see EvalConfig
        // setTemporalConfig/setNumericConfig) simply misses the cache instead
        // of returning a stale, mis-formatted result
        FmtCacheKey cacheKey = new FmtCacheKey(fmtStr, args.ctx.getTemporalConfig(), args.ctx.getNumericConfig());

        @SuppressWarnings("unchecked")
        Map<FmtCacheKey, Fmt> cache = (Map<FmtCacheKey, Fmt>) args.ctx.get(CUSTOM_FMT_CACHE_KEY);
        if (cache == null) {
            cache = new SimpleCache<>(CUSTOM_FMT_CACHE_SIZE);
            args.ctx.put(CUSTOM_FMT_CACHE_KEY, cache);
        }

        return cache.computeIfAbsent(cacheKey, k -> parseCustomFormat(fmtStr, args));
    }

    /**
     * Cache key for parsed custom {@link Fmt} instances. Equality is based on the format string and the identity (not value equality) of the temporal/numeric config in effect
     * at parse time, since those config instances are swapped out wholesale (not mutated) when changed.
     */
    private static final class FmtCacheKey {
        private final String         fmtStr;
        private final TemporalConfig temporalConfig;
        private final NumericConfig  numericConfig;

        private FmtCacheKey(String fmtStr, TemporalConfig temporalConfig, NumericConfig numericConfig) {
            this.fmtStr = fmtStr;
            this.temporalConfig = temporalConfig;
            this.numericConfig = numericConfig;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FmtCacheKey)) {
                return false;
            }
            FmtCacheKey other = (FmtCacheKey) o;
            return fmtStr.equals(other.fmtStr) && temporalConfig == other.temporalConfig && numericConfig == other.numericConfig;
        }

        @Override
        public int hashCode() {
            return Objects.hash(fmtStr, System.identityHashCode(temporalConfig), System.identityHashCode(numericConfig));
        }
    }

    private static Fmt parseCustomFormat(String fmtStr, Args args) {

        ExprBuf buf = new ExprBuf(fmtStr, null);

        // do partial pass to determine what type of format this is
        byte curFormatType = determineFormatType(buf);

        // reset buffer for real parse
        buf.reset(0);

        switch (curFormatType) {
            case FCT_GENERAL:
                return parseCustomGeneralFormat(buf);
            case FCT_DATE:
                return parseCustomDateFormat(buf, args);
            case FCT_NUMBER:
                return parseCustomNumberFormat(buf, args);
            case FCT_TEXT:
                return parseCustomTextFormat(buf);
            default:
                throw new EvalException("Invalid format type " + curFormatType);
        }
    }

    private static byte determineFormatType(ExprBuf buf) {

        while (buf.hasNext()) {
            char c = buf.next();
            byte fmtType = getFormatCodeType(c);
            switch (fmtType) {
                case FCT_UNKNOWN:
                case FCT_LITERAL:
                    // meaningless, ignore for now
                    break;
                case FCT_GENERAL:
                    switch (c) {
                        case QUOTE_CHAR:
                            parseQuotedString(buf);
                            break;
                        case START_COLOR_CHAR:
                            parseColorString(buf);
                            break;
                        case ESCAPE_CHAR:
                        case FILL_ESCAPE_CHAR:
                            if (buf.hasNext()) {
                                buf.next();
                            }
                            break;
                        default:
                            // meaningless, ignore for now
                    }
                    break;
                case FCT_DATE:
                case FCT_NUMBER:
                case FCT_TEXT:
                    // found specific type
                    return fmtType;
                default:
                    throw new EvalException("Invalid format type " + fmtType);
            }
        }

        // no specific type
        return FCT_GENERAL;
    }

    private static Fmt parseCustomGeneralFormat(ExprBuf buf) {

        // a "general" format is actually a "yes/no" format which functions almost
        // exactly like a number format (without any number format specific chars)

        StringBuilder sb = new StringBuilder();
        String[] fmtStrs = new String[NUM_NF_FMTS];
        int fmtIdx = 0;

        boolean done = false;
        while (!done && buf.hasNext()) {
            char c = buf.next();
            int fmtType = getFormatCodeType(c);
            if (fmtType == FCT_GENERAL) {
                switch (c) {
                    case LEFT_ALIGN_CHAR:
                        // no effect
                        break;
                    case QUOTE_CHAR:
                        parseQuotedString(buf, sb);
                        break;
                    case START_COLOR_CHAR:
                        // color strings seem to be ignored
                        parseColorString(buf);
                        break;
                    case ESCAPE_CHAR:
                        if (buf.hasNext()) {
                            sb.append(buf.next());
                        }
                        break;
                    case FILL_ESCAPE_CHAR:
                        // unclear what this actually does. online examples don't seem to
                        // match with experimental results. for now, ignore
                        if (buf.hasNext()) {
                            buf.next();
                        }
                        break;
                    case CHOICE_SEP_CHAR:
                        // yes/no (number) format supports up to 4 formats: pos, neg, zero,
                        // null. after that, ignore the rest
                        if (fmtIdx == NUM_NF_FMTS - 1) {
                            // last possible format, ignore remaining
                            done = true;
                            break;
                        }
                        addCustomGeneralFormat(fmtStrs, fmtIdx++, sb);
                        break;
                    default:
                        sb.append(c);
                }
            } else {
                sb.append(c);
            }
        }

        // fill in remaining formats
        while (fmtIdx < NUM_NF_FMTS) {
            addCustomGeneralFormat(fmtStrs, fmtIdx++, sb);
        }

        return new CustomGeneralFmt(ValueSupport.toValue(fmtStrs[NF_POS_IDX]), ValueSupport.toValue(fmtStrs[NF_NEG_IDX]), ValueSupport.toValue(fmtStrs[NF_ZERO_IDX]),
            ValueSupport.toValue(fmtStrs[NF_NULL_IDX]));
    }

    private static void addCustomGeneralFormat(String[] fmtStrs, int fmtIdx, StringBuilder sb) {
        addCustomNumberFormat(fmtStrs, NO_EXP_TYPES, NO_FMT_TYPES, NO_FMT_TYPES, fmtIdx, sb);
    }

    private static Fmt parseCustomDateFormat(ExprBuf buf, Args args) {

        // keep track of some extra state while parsing the format, whether or not
        // there was an am/pm pattern and whether or not there was a general
        // date/time pattern
        boolean[] fmtState = {false, false};
        List<DateFormatBuilder> dfbs = new ArrayList<>();

        boolean done = false;
        while (!done && buf.hasNext()) {
            char c = buf.next();
            int fmtType = getFormatCodeType(c);
            switch (fmtType) {
                case FCT_GENERAL:
                    switch (c) {
                        case QUOTE_CHAR:
                            String str = parseQuotedString(buf);
                            dfbs.add((dtfb, argsParam, hasAmPmParam, dtType) -> dtfb.appendLiteral(str));
                            break;
                        case START_COLOR_CHAR:
                            // color strings seem to be ignored
                            parseColorString(buf);
                            break;
                        case ESCAPE_CHAR:
                            if (buf.hasNext()) {
                                dfbs.add(buildLiteralCharDFB(buf.next()));
                            }
                            break;
                        case FILL_ESCAPE_CHAR:
                            // unclear what this actually does. online examples don't seem to
                            // match with experimental results. for now, ignore
                            if (buf.hasNext()) {
                                buf.next();
                            }
                            break;
                        case CHOICE_SEP_CHAR:
                            // date/time doesn't use multiple pattern choices, but it does
                            // respect the char. ignore everything after the first choice
                            done = true;
                            break;
                        default:
                            dfbs.add(buildLiteralCharDFB(c));
                    }
                    break;
                case FCT_DATE:
                    parseCustomDateFormatPattern(c, buf, dfbs, fmtState);
                    break;
                default:
                    dfbs.add(buildLiteralCharDFB(c));
            }
        }

        boolean hasAmPm = fmtState[0];
        boolean hasGeneralFormat = fmtState[1];
        if (!hasGeneralFormat) {
            // simple situation, one format for every value
            DateTimeFormatter dtf = createDateTimeFormatter(dfbs, args, hasAmPm, null);
            return new CustomFmt(argsParam -> ValueSupport.toValue(dtf.format(argsParam.getAsLocalDateTime())));
        }

        // we need separate formatters for date, time, and date/time values
        DateTimeFormatter dateFmt = createDateTimeFormatter(dfbs, args, hasAmPm, Value.Type.DATE);
        DateTimeFormatter timeFmt = createDateTimeFormatter(dfbs, args, hasAmPm, Value.Type.TIME);
        DateTimeFormatter dtFmt = createDateTimeFormatter(dfbs, args, hasAmPm, Value.Type.DATE_TIME);

        return new CustomFmt(argsParam -> formatDateTime(argsParam, dateFmt, timeFmt, dtFmt));
    }

    private static void parseCustomDateFormatPattern(char c, ExprBuf buf, List<DateFormatBuilder> dfbs, boolean[] fmtState) {

        if (c == DT_LIT_COLON_CHAR || c == DT_LIT_SLASH_CHAR) {
            // date/time literal char, nothing more to do
            dfbs.add(buildLiteralCharDFB(c));
            return;
        }

        StringBuilder sb = buf.getScratchBuffer();
        sb.append(c);

        char firstChar = c;
        int firstPos = buf.curPos();

        DateFormatBuilder bestMatch = DATE_FMT_BUILDERS.get(sb.toString());
        int bestPos = firstPos;
        while (buf.hasNext()) {
            sb.append(buf.next());
            String tmpPat = sb.toString();
            DateFormatBuilder dfb = DATE_FMT_BUILDERS.get(tmpPat);
            if (dfb == null) {
                // no more possible matches
                break;
            }
            if (dfb != PARTIAL_PREFIX) {
                // this is the longest, valid pattern we have seen so far
                bestMatch = dfb;
                bestPos = buf.curPos();
            }
        }

        if (bestMatch != PARTIAL_PREFIX) {

            // apply valid pattern
            buf.reset(bestPos);
            dfbs.add(bestMatch);

            switch (firstChar) {
                case 'a':
                case 'A':
                    // this was an am/pm pattern
                    fmtState[0] = true;
                    break;
                case 'c':
                    // this was a general date/time format
                    fmtState[1] = true;
                    break;
                default:
                    // don't care
            }

        } else {

            // just consume the first char
            buf.reset(firstPos);
            dfbs.add(buildLiteralCharDFB(firstChar));
        }
    }

    private static DateFormatBuilder buildLiteralCharDFB(char c) {
        return (dtfb, args, hasAmPm, dtType) -> dtfb.appendLiteral(c);
    }

    private static DateTimeFormatter createDateTimeFormatter(List<DateFormatBuilder> dfbs, Args args, boolean hasAmPm, Value.Type dtType) {
        DateTimeFormatterBuilder dtfb = new DateTimeFormatterBuilder();
        dfbs.forEach(d -> d.build(dtfb, args, hasAmPm, dtType));
        return dtfb.toFormatter(args.ctx.getTemporalConfig().getLocale());
    }

    private static Value formatDateTime(Args args, DateTimeFormatter dateFmt, DateTimeFormatter timeFmt, DateTimeFormatter dtFmt) {
        LocalDateTime ldt = args.getAsLocalDateTime();
        DateTimeFormatter fmt = null;
        switch (args.expr.getType()) {
            case DATE:
                fmt = dateFmt;
                break;
            case TIME:
                fmt = timeFmt;
                break;
            default:
                fmt = dtFmt;
        }

        return ValueSupport.toValue(fmt.format(ldt));
    }

    private static Fmt parseCustomNumberFormat(ExprBuf buf, Args args) {

        StringBuilder sb = new StringBuilder();
        String[] fmtStrs = new String[NUM_NF_FMTS];
        int fmtIdx = 0;
        StringBuilder pendingLiteral = new StringBuilder();
        NumberFormatter.NotationType[] expTypes = new NumberFormatter.NotationType[NUM_NF_FMTS];
        boolean[] hasFmts = new boolean[NUM_NF_FMTS];
        boolean[] hasReqDigit = new boolean[NUM_NF_FMTS];

        boolean done = false;
        while (!done && buf.hasNext()) {
            char c = buf.next();
            int fmtType = getFormatCodeType(c);
            switch (fmtType) {
                case FCT_GENERAL:
                    switch (c) {
                        case LEFT_ALIGN_CHAR:
                            // no effect
                            break;
                        case QUOTE_CHAR:
                            parseQuotedString(buf, pendingLiteral);
                            break;
                        case START_COLOR_CHAR:
                            // color strings seem to be ignored
                            parseColorString(buf);
                            break;
                        case ESCAPE_CHAR:
                            if (buf.hasNext()) {
                                pendingLiteral.append(buf.next());
                            }
                            break;
                        case FILL_ESCAPE_CHAR:
                            // unclear what this actually does. online examples don't seem to
                            // match with experimental results. for now, ignore
                            if (buf.hasNext()) {
                                buf.next();
                            }
                            break;
                        case CHOICE_SEP_CHAR:
                            // number format supports up to 4 formats: pos, neg, zero, null.
                            // after that, ignore the rest
                            if (fmtIdx == NUM_NF_FMTS - 1) {
                                // last possible format, ignore remaining
                                done = true;
                                break;
                            }
                            flushPendingNumberLiteral(pendingLiteral, sb);
                            addCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, fmtIdx++, sb);
                            break;
                        default:
                            pendingLiteral.append(c);
                    }
                    break;
                case FCT_NUMBER:
                    hasFmts[fmtIdx] = true;
                    switch (c) {
                        case EXP_E_UC_CHAR:
                            int signChar = buf.peekNext();
                            if (signChar == PLUS_CHAR || signChar == MINUS_CHAR) {
                                buf.next();
                                expTypes[fmtIdx] = signChar == PLUS_CHAR ? NumberFormatter.NotationType.EXP_E_PLUS : NumberFormatter.NotationType.EXP_E_MINUS;
                                flushPendingNumberLiteral(pendingLiteral, sb);
                                sb.append(EXP_E_UC_CHAR);
                            } else {
                                pendingLiteral.append(c);
                            }
                            break;
                        case EXP_E_LC_CHAR:
                            signChar = buf.peekNext();
                            if (signChar == PLUS_CHAR || signChar == MINUS_CHAR) {
                                buf.next();
                                expTypes[fmtIdx] = signChar == PLUS_CHAR ? NumberFormatter.NotationType.EXP_e_PLUS : NumberFormatter.NotationType.EXP_e_MINUS;
                                flushPendingNumberLiteral(pendingLiteral, sb);
                                sb.append(EXP_E_UC_CHAR);
                            } else {
                                pendingLiteral.append(c);
                            }
                            break;
                        case REQ_DIGIT_CHAR:
                            hasReqDigit[fmtIdx] = true;
                            flushPendingNumberLiteral(pendingLiteral, sb);
                            sb.append(c);
                            break;
                        default:
                            // most number format chars pass straight through
                            flushPendingNumberLiteral(pendingLiteral, sb);
                            sb.append(c);
                    }
                    break;
                default:
                    pendingLiteral.append(c);
            }
        }

        // fill in remaining formats
        while (fmtIdx < NUM_NF_FMTS) {
            flushPendingNumberLiteral(pendingLiteral, sb);
            addCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, fmtIdx++, sb);
        }

        return new CustomNumberFmt(createCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, NF_POS_IDX, false, args, buf),
            createCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, NF_NEG_IDX, false, args, buf),
            createCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, NF_ZERO_IDX, true, args, buf),
            createCustomNumberFormat(fmtStrs, expTypes, hasFmts, hasReqDigit, NF_NULL_IDX, true, args, buf));
    }

    private static void addCustomNumberFormat(String[] fmtStrs, NumberFormatter.NotationType[] expTypes, boolean[] hasFmts, boolean[] hasReqDigit, int fmtIdx, StringBuilder sb) {
        if (sb.length() == 0) {
            // do special empty format handling on a per-format-type basis
            switch (fmtIdx) {
                case NF_NEG_IDX:
                    // re-use "pos" format
                    sb.append('-').append(fmtStrs[NF_POS_IDX]);
                    expTypes[NF_NEG_IDX] = expTypes[NF_POS_IDX];
                    hasFmts[NF_NEG_IDX] = hasFmts[NF_POS_IDX];
                    hasReqDigit[NF_NEG_IDX] = hasReqDigit[NF_POS_IDX];
                    break;
                case NF_ZERO_IDX:
                    // re-use "pos" format
                    sb.append(fmtStrs[NF_POS_IDX]);
                    expTypes[NF_ZERO_IDX] = expTypes[NF_POS_IDX];
                    hasFmts[NF_ZERO_IDX] = hasFmts[NF_POS_IDX];
                    hasReqDigit[NF_ZERO_IDX] = hasReqDigit[NF_POS_IDX];
                    break;
                default:
                    // use empty string result
            }
        }

        fmtStrs[fmtIdx] = sb.toString();
        sb.setLength(0);
    }

    private static void flushPendingNumberLiteral(StringBuilder pendingLiteral, StringBuilder sb) {
        if (pendingLiteral.length() == 0) {
            return;
        }

        if (pendingLiteral.length() == 1 && pendingLiteral.charAt(0) == SINGLE_QUOTE_CHAR) {
            // handle standalone single quote
            sb.append(SINGLE_QUOTE_CHAR).append(SINGLE_QUOTE_CHAR);
            pendingLiteral.setLength(0);
            return;
        }

        sb.append(SINGLE_QUOTE_CHAR);
        int startPos = sb.length();
        sb.append(pendingLiteral);

        // we need to quote any single quotes in the literal string
        for (int i = startPos; i < sb.length(); ++i) {
            char c = sb.charAt(i);
            if (c == SINGLE_QUOTE_CHAR) {
                sb.insert(++i, SINGLE_QUOTE_CHAR);
            }
        }

        sb.append(SINGLE_QUOTE_CHAR);
        pendingLiteral.setLength(0);
    }

    private static BDFormat createCustomNumberFormat(String[] fmtStrs, NumberFormatter.NotationType[] expTypes, boolean[] hasFmts, boolean[] hasReqDigit, int fmtIdx, boolean isZeroFmt, Args args,
        ExprBuf buf) {

        String fmtStr = fmtStrs[fmtIdx];
        if (!hasFmts[fmtIdx]) {
            // convert the literal string to a dummy number format
            if (!fmtStr.isEmpty()) {
                // strip quoting
                StringBuilder sb = buf.getScratchBuffer().append(fmtStr).deleteCharAt(fmtStr.length() - 1).deleteCharAt(0);
                if (sb.length() > 0) {
                    for (int i = 0; i < sb.length(); ++i) {
                        if (sb.charAt(i) == SINGLE_QUOTE_CHAR) {
                            // delete next single quote char
                            sb.deleteCharAt(++i);
                        }
                    }
                } else {
                    // this was a single, literal single quote
                    sb.append(SINGLE_QUOTE_CHAR);
                }
                fmtStr = sb.toString();
            }
            return new LiteralBDFormat(fmtStr);
        }

        NumberFormatter.NotationType expType = expTypes[fmtIdx];
        DecimalFormat df = args.ctx.createDecimalFormat(fmtStr);

        if (df.getMaximumFractionDigits() > 0) {
            // if the decimal is included in the format, access always shows it
            df.setDecimalSeparatorAlwaysShown(true);
        }

        if (expType != null) {
            NumberFormat nf = new NumberFormatter.ScientificFormat(df, expType);
            if (isZeroFmt) {
                return new LiteralBDFormat(nf.format(BigDecimal.ZERO));
            }
            return new BaseBDFormat(nf);
        }

        if (!hasReqDigit[fmtIdx]) {
            // java likes to force extra 0's while access doesn't
            df.setMinimumIntegerDigits(0);
        }

        if (isZeroFmt) {

            String zeroVal = df.format(BigDecimal.ZERO);
            if (!hasReqDigit[fmtIdx]) {
                // java forces a 0 but access doesn't. delete any 0 chars which were
                // inserted by the java format
                int prefLen = df.getPositivePrefix().length();
                int len = zeroVal.length() - df.getPositiveSuffix().length();
                StringBuilder sb = buf.getScratchBuffer().append(zeroVal);
                for (int i = len - 1; i >= prefLen; --i) {
                    if (sb.charAt(i) == '0') {
                        sb.deleteCharAt(i);
                    }
                }
                zeroVal = sb.toString();
            }

            return new LiteralBDFormat(zeroVal);
        }

        return new DecimalBDFormat(df);
    }

    private static Fmt parseCustomTextFormat(ExprBuf buf) {

        Fmt fmt = null;

        List<BiConsumer<StringBuilder, CharSource>> subFmts = new ArrayList<>();
        int numPlaceholders = 0;
        boolean rightAligned = true;
        TextCase textCase = TextCase.NONE;
        StringBuilder pendingLiteral = new StringBuilder();
        boolean hasFmtChars = false;

        boolean done = false;
        while (!done && buf.hasNext()) {
            char c = buf.next();
            hasFmtChars = true;
            int fmtType = getFormatCodeType(c);
            switch (fmtType) {
                case FCT_GENERAL:
                    switch (c) {
                        case LEFT_ALIGN_CHAR:
                            rightAligned = false;
                            break;
                        case QUOTE_CHAR:
                            parseQuotedString(buf, pendingLiteral);
                            break;
                        case START_COLOR_CHAR:
                            // color strings seem to be ignored
                            parseColorString(buf);
                            break;
                        case ESCAPE_CHAR:
                            if (buf.hasNext()) {
                                pendingLiteral.append(buf.next());
                            }
                            break;
                        case FILL_ESCAPE_CHAR:
                            // unclear what this actually does. online examples don't seem to
                            // match with experimental results. for now, ignore
                            if (buf.hasNext()) {
                                buf.next();
                            }
                            break;
                        case CHOICE_SEP_CHAR:
                            // text format supports up to 2 formats: normal and empty/null.
                            // after that, ignore the rest
                            if (fmt != null) {
                                // ignore remaining format
                                done = true;
                                break;
                            }
                            flushPendingTextLiteral(pendingLiteral, subFmts);
                            fmt = new CharSourceFmt(subFmts, numPlaceholders, rightAligned, textCase);
                            // reset for next format
                            subFmts = new ArrayList<>();
                            numPlaceholders = 0;
                            rightAligned = true;
                            textCase = TextCase.NONE;
                            hasFmtChars = false;
                            break;
                        default:
                            pendingLiteral.append(c);
                    }
                    break;
                case FCT_TEXT:
                    switch (c) {
                        case REQ_PLACEHOLDER_CHAR:
                            flushPendingTextLiteral(pendingLiteral, subFmts);
                            numPlaceholders++;
                            subFmts.add((sb, cs) -> {
                                int tmp = cs.next();
                                sb.append(tmp != NO_CHAR ? (char) tmp : ' ');
                            });
                            break;
                        case OPT_PLACEHOLDER_CHAR:
                            flushPendingTextLiteral(pendingLiteral, subFmts);
                            numPlaceholders++;
                            subFmts.add((sb, cs) -> {
                                int tmp = cs.next();
                                if (tmp != NO_CHAR) {
                                    sb.append((char) tmp);
                                }
                            });
                            break;
                        case TO_UPPER_CHAR:
                            // an uppper and lower symbol cancel each other out
                            textCase = textCase == TextCase.LOWER ? TextCase.NONE : TextCase.UPPER;
                            break;
                        case TO_LOWER_CHAR:
                            // an uppper and lower symbol cancel each other out
                            textCase = textCase == TextCase.UPPER ? TextCase.NONE : TextCase.LOWER;
                            break;
                        default:
                            pendingLiteral.append(c);
                    }
                    break;
                default:
                    pendingLiteral.append(c);
            }
        }

        flushPendingTextLiteral(pendingLiteral, subFmts);

        Fmt emptyFmt;
        if (fmt == null) {
            fmt = new CharSourceFmt(subFmts, numPlaceholders, rightAligned, textCase);
            emptyFmt = NULL_FMT;
        } else {
            emptyFmt = hasFmtChars ? new CharSourceFmt(subFmts, numPlaceholders, rightAligned, textCase) : NULL_FMT;
        }

        return new CustomFmt(fmt, emptyFmt);
    }

    private static void flushPendingTextLiteral(StringBuilder pendingLiteral, List<BiConsumer<StringBuilder, CharSource>> subFmts) {
        if (pendingLiteral.length() == 0) {
            return;
        }

        String literal = pendingLiteral.toString();
        pendingLiteral.setLength(0);
        subFmts.add((sb, cs) -> sb.append(literal));
    }

    public static String createNumberFormatPattern(NumPatternType numPatType, int numDecDigits, boolean incLeadDigit, boolean negParens, int numGroupDigits) {

        StringBuilder fmt = new StringBuilder();

        numPatType.appendPrefix(fmt);

        if (numGroupDigits > 0) {
            fmt.append("#,");
            fmt.append(StringUtil.repeat("#", Math.max(0, numGroupDigits - 1)));
        }

        fmt.append(incLeadDigit ? "0" : "#");
        if (numDecDigits > 0) {
            fmt.append('.');
            fmt.append(StringUtil.repeat("0", Math.max(0, numDecDigits)));
        }

        numPatType.appendSuffix(fmt);

        if (negParens) {
            // the javadocs claim the second pattern does not need to be fully
            // defined, but it doesn't seem to work that way
            String mainPat = fmt.toString();
            fmt.append(";(").append(mainPat).append(')');
        }

        return fmt.toString();
    }

    private static byte getFormatCodeType(char c) {
        if (c < 127) {
            return FORMAT_CODE_TYPES[c];
        }
        return FCT_UNKNOWN;
    }

    private static void setFormatCodeTypes(String chars, byte type) {
        for (int i = 0; i < chars.length(); i++) {
            FORMAT_CODE_TYPES[chars.charAt(i)] = type;
        }
    }

    private static String parseQuotedString(ExprBuf buf) {
        return ExpressionTokenizer.parseStringUntil(buf, null, QUOTE_CHAR, true);
    }

    private static void parseQuotedString(ExprBuf buf, StringBuilder sb) {
        ExpressionTokenizer.parseStringUntil(buf, null, QUOTE_CHAR, true, sb);
    }

    private static String parseColorString(ExprBuf buf) {
        return ExpressionTokenizer.parseStringUntil(buf, START_COLOR_CHAR, END_COLOR_CHAR, false);
    }

    private static void fillInPartialPrefixes() {
        List<String> validPrefixes = new ArrayList<>(DATE_FMT_BUILDERS.keySet());
        for (String validPrefix : validPrefixes) {
            int len = validPrefix.length();
            while (len > 1) {
                len--;
                validPrefix = validPrefix.substring(0, len);
                DATE_FMT_BUILDERS.putIfAbsent(validPrefix, PARTIAL_PREFIX);
            }
        }
    }

    private static void putPredefFormat(String key, Fmt fmt) {
        // predefined formats return empty string for null
        Fmt wrapFmt = args -> args.isNullOrEmptyString() ? ValueSupport.EMPTY_STR_VAL : fmt.format(args);
        PREDEF_FMTS.put(key, wrapFmt);
    }

    private static final class PredefDateFmt implements Fmt {
        private final TemporalConfig.Type type;

        private PredefDateFmt(TemporalConfig.Type type) {
            this.type = type;
        }

        @Override
        public Value format(Args args) {
            DateTimeFormatter dtf = args.ctx.createDateFormatter(args.ctx.getTemporalConfig().getDateTimeFormat(type));
            return ValueSupport.toValue(dtf.format(args.getAsLocalDateTime()));
        }
    }

    private static final class PredefBoolFmt implements Fmt {
        private final Value trueVal;
        private final Value falseVal;

        private PredefBoolFmt(String trueStr, String falseStr) {
            trueVal = ValueSupport.toValue(trueStr);
            falseVal = ValueSupport.toValue(falseStr);
        }

        @Override
        public Value format(Args args) {
            return args.getAsBoolean() ? trueVal : falseVal;
        }
    }

    private abstract static class BaseNumberFmt implements Fmt {
        @Override
        public Value format(Args args) {
            NumberFormat df = getNumberFormat(args);
            return ValueSupport.toValue(df.format(args.getAsBigDecimal()));
        }

        protected abstract NumberFormat getNumberFormat(Args args);
    }

    private static final class PredefNumberFmt extends BaseNumberFmt {
        private final NumericConfig.Type type;

        private PredefNumberFmt(NumericConfig.Type type) {
            this.type = type;
        }

        @Override
        protected NumberFormat getNumberFormat(Args args) {
            return args.ctx.createDecimalFormat(args.ctx.getNumericConfig().getNumberFormat(type));
        }
    }

    private static final class ScientificPredefNumberFmt extends BaseNumberFmt {
        @Override
        protected NumberFormat getNumberFormat(Args args) {
            NumberFormat df = args.ctx.createDecimalFormat(args.ctx.getNumericConfig().getNumberFormat(NumericConfig.Type.SCIENTIFIC));
            df = new NumberFormatter.ScientificFormat(df);
            return df;
        }
    }

    private static final class SimpleDFB implements DateFormatBuilder {
        private final String pat;

        private SimpleDFB(String pat) {
            this.pat = pat;
        }

        @Override
        public void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtType) {
            dtfb.appendPattern(pat);
        }
    }

    private static final class HourlyDFB implements DateFormatBuilder {
        private final String pat12;
        private final String pat24;

        private HourlyDFB(String pat12, String pat24) {
            this.pat12 = pat12;
            this.pat24 = pat24;
        }

        @Override
        public void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtTypePm) {
            // annoyingly the "hour" patterns are the same and depend on the
            // existence of the am/pm pattern to determine how they function (12 vs
            // 24 hour).
            dtfb.appendPattern(hasAmPm ? pat12 : pat24);
        }
    }

    private static final class PredefDFB implements DateFormatBuilder {
        private final TemporalConfig.Type type;

        private PredefDFB(TemporalConfig.Type type) {
            this.type = type;
        }

        @Override
        public void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtType) {
            dtfb.appendPattern(args.ctx.getTemporalConfig().getDateTimeFormat(type));
        }
    }

    private abstract static class WeekBasedDFB implements DateFormatBuilder {
        @Override
        public void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtType) {
            dtfb.appendValue(getField(DefaultDateFunctions.weekFields(args.firstDay, args.firstWeekType)));
        }

        protected abstract TemporalField getField(WeekFields weekFields);
    }

    private static final class AmPmDFB extends AbstractMap<Long, String> implements DateFormatBuilder {
        private static final Long ZERO_KEY = 0L;
        private final String      am;
        private final String      pm;

        private AmPmDFB(String _am, String _pm) {
            am = _am;
            pm = _pm;
        }

        @Override
        public void build(DateTimeFormatterBuilder dtfb, Args args, boolean hasAmPm, Value.Type dtType) {
            dtfb.appendText(ChronoField.AMPM_OF_DAY, this);
        }

        @Override
        public int size() {
            return 2;
        }

        @Override
        public String get(Object key) {
            return ZERO_KEY.equals(key) ? am : pm;
        }

        @Override
        public Set<Map.Entry<Long, String>> entrySet() {
            return new AbstractSet<Map.Entry<Long, String>>() {
                @Override
                public int size() {
                    return 2;
                }

                @Override
                public Iterator<Map.Entry<Long, String>> iterator() {
                    List<Entry<Long, String>> list = Collections.unmodifiableList(Arrays.asList(new AbstractMap.SimpleImmutableEntry<>(0L, am), new AbstractMap.SimpleImmutableEntry<>(1L, pm)));
                    return list.iterator();
                }
            };
        }
    }

    private static final class CustomFmt implements Fmt {
        private final Fmt fmt;
        private final Fmt emptyFmt;

        private CustomFmt(Fmt fmt) {
            this(fmt, NULL_FMT);
        }

        private CustomFmt(Fmt fmt, Fmt emptyFmt) {
            this.fmt = fmt;
            this.emptyFmt = emptyFmt;
        }

        @Override
        public Value format(Args args) {
            Fmt curFmt = fmt;
            if (args.maybeCoerceToEmptyString()) {
                curFmt = emptyFmt;
            }
            return curFmt.format(args);
        }
    }

    private static final class CharSourceFmt implements Fmt {
        private final List<BiConsumer<StringBuilder, CharSource>> subFmts;
        private final int                                         numPlaceholders;
        private final boolean                                     rightAligned;
        private final TextCase                                    textCase;

        private CharSourceFmt(List<BiConsumer<StringBuilder, CharSource>> subFmts, int numPlaceholders, boolean rightAligned, TextCase textCase) {
            this.subFmts = subFmts;
            this.numPlaceholders = numPlaceholders;
            this.rightAligned = rightAligned;
            this.textCase = textCase;
        }

        @Override
        public Value format(Args args) {
            CharSource cs = new CharSource(args.getAsString(), numPlaceholders, rightAligned, textCase);
            StringBuilder sb = new StringBuilder();
            subFmts.forEach(fmt -> fmt.accept(sb, cs));
            cs.appendRemaining(sb);
            return ValueSupport.toValue(sb.toString());
        }
    }

    private static final class CharSource {
        private int            prefLen;
        private final String   str;
        private int            strPos;
        private final TextCase textCase;

        private CharSource(String str, int len, boolean rightAligned, TextCase textCase) {
            this.str = str;
            this.textCase = textCase;
            int strLen = str.length();
            if (len > strLen) {
                if (rightAligned) {
                    prefLen = len - strLen;
                }
            } else if (len < strLen && !rightAligned) {
                // it doesn't make sense to me, but the meaning of "right aligned"
                // seems to flip when the string is longer than the format length
                strPos = strLen - len;
            }
        }

        public int next() {
            if (prefLen > 0) {
                --prefLen;
                return NO_CHAR;
            }
            if (strPos < str.length()) {
                return textCase.apply(str.charAt(strPos++));
            }
            return NO_CHAR;
        }

        public void appendRemaining(StringBuilder sb) {
            int strLen = str.length();
            while (strPos < strLen) {
                sb.append(textCase.apply(str.charAt(strPos++)));
            }
        }
    }

    private abstract static class BaseCustomNumberFmt implements Fmt {
        @Override
        public Value format(Args args) {
            if (args.expr.isNull()) {
                return formatNull(args);
            }

            BigDecimal bd = args.getAsBigDecimal();
            int cmp = BigDecimal.ZERO.compareTo(bd);

            if (cmp < 0) {
                return formatPos(bd, args);
            }
            return cmp > 0 ? formatNeg(bd, args) : formatZero(bd, args);
        }

        protected abstract Value formatNull(Args args);

        protected abstract Value formatPos(BigDecimal bd, Args args);

        protected abstract Value formatNeg(BigDecimal bd, Args args);

        protected abstract Value formatZero(BigDecimal bd, Args args);
    }

    private static final class CustomGeneralFmt extends BaseCustomNumberFmt {
        private final Value posVal;
        private final Value negVal;
        private final Value zeroVal;
        private final Value nullVal;

        private CustomGeneralFmt(Value posVal, Value negVal, Value zeroVal, Value nullVal) {
            this.posVal = posVal;
            this.negVal = negVal;
            this.zeroVal = zeroVal;
            this.nullVal = nullVal;
        }

        @Override
        protected Value formatNull(Args args) {
            return nullVal;
        }

        @Override
        protected Value formatPos(BigDecimal bd, Args args) {
            return posVal;
        }

        @Override
        protected Value formatNeg(BigDecimal bd, Args args) {
            return negVal;
        }

        @Override
        protected Value formatZero(BigDecimal bd, Args args) {
            return zeroVal;
        }
    }

    private static final class CustomNumberFmt extends BaseCustomNumberFmt {
        private final BDFormat posFmt;
        private final BDFormat negFmt;
        private final BDFormat zeroFmt;
        private final BDFormat nullFmt;

        private CustomNumberFmt(BDFormat posFmt, BDFormat negFmt, BDFormat zeroFmt, BDFormat nullFmt) {
            this.posFmt = posFmt;
            this.negFmt = negFmt;
            this.zeroFmt = zeroFmt;
            this.nullFmt = nullFmt;
        }

        private Value formatMaybeZero(BigDecimal bd, BDFormat fmt) {
            // in theory we want to use the given format. however, if, due to
            // rounding, we end up with a number equivalent to zero, then we fall
            // back to the zero format. if we are using scientific notation,
            // however, then don't worry about this
            int maxDecDigits = fmt.getMaxDecimalDigits();
            if (maxDecDigits < bd.scale()) {
                bd = bd.setScale(maxDecDigits, NumberFormatter.ROUND_MODE);
                if (BigDecimal.ZERO.compareTo(bd) == 0) {
                    // fall back to zero format
                    fmt = zeroFmt;
                }
            }

            return ValueSupport.toValue(fmt.format(bd));
        }

        @Override
        protected Value formatNull(Args args) {
            return ValueSupport.toValue(nullFmt.format(BigDecimal.ZERO));
        }

        @Override
        protected Value formatPos(BigDecimal bd, Args args) {
            return formatMaybeZero(bd, posFmt);
        }

        @Override
        protected Value formatNeg(BigDecimal bd, Args args) {
            return formatMaybeZero(bd.negate(), negFmt);
        }

        @Override
        protected Value formatZero(BigDecimal bd, Args args) {
            return ValueSupport.toValue(zeroFmt.format(bd));
        }
    }

    private abstract static class BDFormat {
        public int getMaxDecimalDigits() {
            return Integer.MAX_VALUE;
        }

        public abstract String format(BigDecimal bd);
    }

    private static final class LiteralBDFormat extends BDFormat {
        private final String str;

        private LiteralBDFormat(String str) {
            this.str = str;
        }

        @Override
        public String format(BigDecimal bd) {
            return str;
        }
    }

    private static class BaseBDFormat extends BDFormat {
        private final NumberFormat nf;

        private BaseBDFormat(NumberFormat nf) {
            this.nf = nf;
        }

        @Override
        public String format(BigDecimal bd) {
            return nf.format(bd);
        }
    }

    private static final class DecimalBDFormat extends BaseBDFormat {
        private final int maxDecDigits;

        private DecimalBDFormat(DecimalFormat df) {
            super(df);

            int digits = df.getMaximumFractionDigits();
            int mult = df.getMultiplier();
            while (mult > 1) {
                digits++;
                mult /= 10;
            }
            maxDecDigits = digits;
        }

        @Override
        public int getMaxDecimalDigits() {
            return maxDecDigits;
        }
    }
}
