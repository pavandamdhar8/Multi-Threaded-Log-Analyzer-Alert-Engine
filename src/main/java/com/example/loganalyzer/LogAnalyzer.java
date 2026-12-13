package com.example.loganalyzer;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LogAnalyzer {
    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2})?)");
    private static final Pattern LEVEL_PATTERN = Pattern.compile(
            "\\b(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)\\b", Pattern.CASE_INSENSITIVE);
    private static final List<String> LEVELS =
            List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "UNCLASSIFIED");

    private LogAnalyzer() {
    }

    public static void main(String[] args) {
        try {
            Config config = Config.parse(args);
            if (config.help) {
                printUsage();
                return;
            }

            AnalysisResult result = analyze(config);
            if (config.format == ReportFormat.TEXT) {
                printReport(config, result);
            } else {
                String report = config.format == ReportFormat.JSON
                        ? toJson(config, result)
                        : toCsv(config, result);
                if (config.output != null) {
                    Files.writeString(config.output, report, StandardCharsets.UTF_8);
                    System.out.println("Report written to: " + config.output.toAbsolutePath().normalize());
                } else {
                    System.out.print(report);
                }
            }
        } catch (IllegalArgumentException ex) {
            System.err.println("Error: " + ex.getMessage());
            printUsage();
            System.exit(2);
        } catch (IOException ex) {
            System.err.println("Unable to read or analyze log file: " + ex.getMessage());
            System.exit(1);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            System.err.println("Analysis was interrupted.");
            System.exit(1);
        }
    }

    private static AnalysisResult analyze(Config config) throws IOException, InterruptedException {
        ConcurrentMap<String, LongAdder> severityCounts = new ConcurrentHashMap<>();
        ConcurrentMap<Long, LongAdder> errorWindows = new ConcurrentHashMap<>();
        LongAdder totalLines = new LongAdder();
        LongAdder missingTimestamps = new LongAdder();

        int queueCapacity = Math.max(256, config.threads * 64);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                config.threads,
                config.threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new ThreadPoolExecutor.CallerRunsPolicy());

        try (BufferedReader reader = Files.newBufferedReader(config.file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                final String logLine = line;
                executor.execute(() -> processLine(
                        logLine, config.windowSeconds, severityCounts, errorWindows,
                        totalLines, missingTimestamps));
            }
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ex) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                throw ex;
            }
        }

        Map<String, Long> counts = new TreeMap<>();
        for (String level : LEVELS) {
            LongAdder count = severityCounts.get(level);
            if (count != null) {
                counts.put(level, count.sum());
            }
        }

        List<Alert> alerts = new ArrayList<>();
        for (Map.Entry<Long, LongAdder> entry : errorWindows.entrySet()) {
            long count = entry.getValue().sum();
            if (count >= config.errorThreshold) {
                long windowStart = Math.multiplyExact(entry.getKey(), config.windowSeconds);
                alerts.add(new Alert(Instant.ofEpochSecond(windowStart), count));
            }
        }
        alerts.sort(Comparator.comparing(alert -> alert.windowStart));

        return new AnalysisResult(totalLines.sum(), missingTimestamps.sum(), counts, alerts);
    }

    static void processLine(
            String line,
            long windowSeconds,
            ConcurrentMap<String, LongAdder> severityCounts,
            ConcurrentMap<Long, LongAdder> errorWindows,
            LongAdder totalLines,
            LongAdder missingTimestamps) {
        totalLines.increment();

        Matcher levelMatcher = LEVEL_PATTERN.matcher(line);
        String level = levelMatcher.find() ? levelMatcher.group(1).toUpperCase() : "UNCLASSIFIED";
        if ("WARNING".equals(level)) {
            level = "WARN";
        }
        severityCounts.computeIfAbsent(level, ignored -> new LongAdder()).increment();

        Matcher timestampMatcher = TIMESTAMP_PATTERN.matcher(line);
        if (!timestampMatcher.find()) {
            missingTimestamps.increment();
            return;
        }

        Instant timestamp;
        try {
            timestamp = parseTimestamp(timestampMatcher.group(1));
        } catch (DateTimeParseException ex) {
            missingTimestamps.increment();
            return;
        }

        if ("ERROR".equals(level) || "FATAL".equals(level)) {
            long window = Math.floorDiv(timestamp.getEpochSecond(), windowSeconds);
            errorWindows.computeIfAbsent(window, ignored -> new LongAdder()).increment();
        }
    }

    static Instant parseTimestamp(String value) {
        String normalized = value.replace(' ', 'T');
        if (normalized.endsWith("Z") || hasExplicitOffset(normalized)) {
            return OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_DATE_TIME).toInstant();
        }
        LocalDateTime localDateTime = LocalDateTime.parse(normalized, DateTimeFormatter.ISO_DATE_TIME);
        return localDateTime.toInstant(ZoneOffset.UTC);
    }

    private static boolean hasExplicitOffset(String value) {
        int timeSeparator = value.indexOf('T');
        return timeSeparator >= 0
                && (value.indexOf('+', timeSeparator) >= 0 || value.indexOf('-', timeSeparator) >= 0);
    }

    private static void printReport(Config config, AnalysisResult result) {
        System.out.println("Multi-Threaded Log Analyzer");
        System.out.println("===========================");
        System.out.println("File: " + config.file.toAbsolutePath().normalize());
        System.out.println("Worker threads: " + config.threads);
        System.out.println("Lines processed: " + result.totalLines);
        System.out.println("Lines without a valid leading timestamp: " + result.missingTimestamps);
        System.out.println();
        System.out.println("Severity counts:");
        for (String level : LEVELS) {
            long count = result.severityCounts.getOrDefault(level, 0L);
            System.out.printf("  %-12s %d%n", level + ":", count);
        }
        System.out.println();
        System.out.printf("Alerts (at least %d ERROR/FATAL entries in a %d-second UTC window):%n",
                config.errorThreshold, config.windowSeconds);
        if (result.alerts.isEmpty()) {
            System.out.println("  None");
            return;
        }
        for (Alert alert : result.alerts) {
            Instant windowEnd = alert.windowStart.plusSeconds(config.windowSeconds);
            System.out.printf("  [ALERT] %d ERROR/FATAL entries between %s and %s%n",
                    alert.count, alert.windowStart, windowEnd);
        }
    }

    private static String toJson(Config config, AnalysisResult result) {
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"file\":\"").append(jsonEscape(config.file.toAbsolutePath().normalize().toString())).append("\",\n");
        json.append("  \"workerThreads\":").append(config.threads).append(",\n");
        json.append("  \"windowSeconds\":").append(config.windowSeconds).append(",\n");
        json.append("  \"errorThreshold\":").append(config.errorThreshold).append(",\n");
        json.append("  \"linesProcessed\":").append(result.totalLines).append(",\n");
        json.append("  \"linesWithoutValidTimestamp\":").append(result.missingTimestamps).append(",\n");
        json.append("  \"severityCounts\":{");
        boolean first = true;
        for (String level : LEVELS) {
            if (!first) {
                json.append(',');
            }
            json.append('\"').append(level.toLowerCase()).append("\":")
                    .append(result.severityCounts.getOrDefault(level, 0L));
            first = false;
        }
        json.append("},\n");
        json.append("  \"alerts\":[");
        for (int i = 0; i < result.alerts.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            Alert alert = result.alerts.get(i);
            json.append("\n    {\"windowStart\":\"").append(alert.windowStart)
                    .append("\",\"windowEnd\":\"")
                    .append(alert.windowStart.plusSeconds(config.windowSeconds))
                    .append("\",\"count\":").append(alert.count).append('}');
        }
        if (!result.alerts.isEmpty()) {
            json.append('\n');
        }
        json.append("  ]\n}");
        return json.append('\n').toString();
    }

    private static String toCsv(Config config, AnalysisResult result) {
        StringBuilder csv = new StringBuilder();
        csv.append("record_type,file,worker_threads,window_seconds,error_threshold,");
        csv.append("lines_processed,lines_without_valid_timestamp,level,count,window_start,window_end\n");
        String file = csvEscape(config.file.toAbsolutePath().normalize().toString());
        for (String level : LEVELS) {
            csv.append("severity,").append(file).append(',').append(config.threads).append(',')
                    .append(config.windowSeconds).append(',').append(config.errorThreshold).append(',')
                    .append(result.totalLines).append(',').append(result.missingTimestamps).append(',')
                    .append(level).append(',')
                    .append(result.severityCounts.getOrDefault(level, 0L))
                    .append(",,\n");
        }
        for (Alert alert : result.alerts) {
            csv.append("alert,").append(file).append(',').append(config.threads).append(',')
                    .append(config.windowSeconds).append(',').append(config.errorThreshold).append(',')
                    .append(result.totalLines).append(',').append(result.missingTimestamps).append(',')
                    .append(",").append(alert.count).append(',')
                    .append(alert.windowStart).append(',')
                    .append(alert.windowStart.plusSeconds(config.windowSeconds))
                    .append('\n');
        }
        return csv.toString();
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static String csvEscape(String value) {
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }

    private static void printUsage() {
        System.out.println("Usage: java -jar multi-threaded-log-analyzer.jar --file <path> [options]");
        System.out.println("Options:");
        System.out.println("  --format <text|json|csv> Output format (default: text)");
        System.out.println("  --output <path>         Write the report to a UTF-8 file");
        System.out.println("  --threads <n>          Worker threads (default: available processors)");
        System.out.println("  --window-seconds <n>   Alert window size in seconds (default: 60)");
        System.out.println("  --error-threshold <n>  ERROR/FATAL entries that trigger an alert (default: 5)");
        System.out.println("  --help                 Show this help");
    }

    private enum ReportFormat {
        TEXT,
        JSON,
        CSV
    }

    private static final class Config {
        private Path file;
        private Path output;
        private int threads = Runtime.getRuntime().availableProcessors();
        private long windowSeconds = 60;
        private long errorThreshold = 5;
        private ReportFormat format = ReportFormat.TEXT;
        private boolean help;

        private static Config parse(String[] args) {
            Config config = new Config();
            for (int i = 0; i < args.length; i++) {
                String argument = args[i];
                switch (argument) {
                    case "--help":
                        config.help = true;
                        break;
                    case "--file":
                        config.file = Path.of(requireValue(args, ++i, argument));
                        break;
                    case "--output":
                        config.output = Path.of(requireValue(args, ++i, argument));
                        break;
                    case "--format":
                        config.format = parseReportFormat(requireValue(args, ++i, argument));
                        break;
                    case "--threads":
                        config.threads = parsePositiveInt(requireValue(args, ++i, argument), argument);
                        break;
                    case "--window-seconds":
                        config.windowSeconds = parsePositiveLong(requireValue(args, ++i, argument), argument);
                        break;
                    case "--error-threshold":
                        config.errorThreshold = parsePositiveLong(requireValue(args, ++i, argument), argument);
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown option: " + argument);
                }
            }

            if (!config.help && config.file == null) {
                throw new IllegalArgumentException("The --file option is required.");
            }
            return config;
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option + ".");
            }
            return args[index];
        }

        private static int parsePositiveInt(String value, String option) {
            long parsed = parsePositiveLong(value, option);
            if (parsed > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(option + " must not exceed " + Integer.MAX_VALUE + ".");
            }
            return (int) parsed;
        }

        private static long parsePositiveLong(String value, String option) {
            try {
                long parsed = Long.parseLong(value);
                if (parsed <= 0) {
                    throw new IllegalArgumentException(option + " must be greater than zero.");
                }
                return parsed;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(option + " must be a positive integer.");
            }
        }

        private static ReportFormat parseReportFormat(String value) {
            try {
                return ReportFormat.valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("--format must be text, json, or csv.");
            }
        }
    }

    private static final class AnalysisResult {
        private final long totalLines;
        private final long missingTimestamps;
        private final Map<String, Long> severityCounts;
        private final List<Alert> alerts;

        private AnalysisResult(
                long totalLines, long missingTimestamps, Map<String, Long> severityCounts, List<Alert> alerts) {
            this.totalLines = totalLines;
            this.missingTimestamps = missingTimestamps;
            this.severityCounts = severityCounts;
            this.alerts = alerts;
        }
    }

    private static final class Alert {
        private final Instant windowStart;
        private final long count;

        private Alert(Instant windowStart, long count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }
}
