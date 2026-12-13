# Multi-Threaded Log Analyzer & Alert Engine

A Java command-line tool that analyzes a UTF-8 log file using multiple worker threads. It counts log severities and raises alerts for `ERROR` or `FATAL` entries in fixed UTC time windows.

## Requirements

- Java 11 or later
- Maven 3.6 or later

## Build

```powershell
mvn package
```

This creates `target/multi-threaded-log-analyzer-1.0.0.jar`.

## Run

```powershell
java -jar target/multi-threaded-log-analyzer-1.0.0.jar --file sample.log
```

Example with custom workers and alert settings:

```powershell
java -jar target/multi-threaded-log-analyzer-1.0.0.jar --file sample.log --threads 4 --window-seconds 30 --error-threshold 2
```

## Options

| Option | Default | Description |
| --- | --- | --- |
| `--file <path>` | Required | Log file to analyze |
| `--threads <n>` | Available processors | Fixed worker-thread count |
| `--window-seconds <n>` | `60` | Fixed UTC alert-window length |
| `--error-threshold <n>` | `5` | Required `ERROR`/`FATAL` count |
| `--format <text\|json\|csv>` | `text` | Report format |
| `--output <path>` | Console | Write the report to a UTF-8 file |
| `--help` | - | Print command usage |

All numeric option values must be positive integers.

## Reports

Print JSON:

```powershell
java -jar target/multi-threaded-log-analyzer-1.0.0.jar --file sample.log --format json
```

Save a JSON or CSV report:

```powershell
java -jar target/multi-threaded-log-analyzer-1.0.0.jar --file sample.log --format json --output report.json
java -jar target/multi-threaded-log-analyzer-1.0.0.jar --file sample.log --format csv --output report.csv
```

## Log Format

Severity keywords are matched case-insensitively:

```text
TRACE, DEBUG, INFO, WARN, WARNING, ERROR, FATAL
```

`WARNING` is counted as `WARN`. Lines without a recognized keyword are counted as `UNCLASSIFIED`.

Timestamped lines should begin with:

```text
yyyy-MM-dd'T'HH:mm:ss
```

Fractional seconds and UTC offsets are supported, for example:

```text
2026-12-12T10:00:01Z ERROR Database connection failed
2026-12-12T12:00:01+02:00 FATAL Service unavailable
```

A timestamp without an offset is interpreted as UTC. Invalid or missing leading timestamps still count toward severity totals but do not contribute to alerts.

## Alert Windows

Alerts use fixed windows aligned to Unix epoch time. For example, a 30-second window groups timestamps into intervals such as `[10:00:00Z, 10:00:30Z)`. Windows are not sliding windows.

An alert is reported when one window contains at least `--error-threshold` entries classified as `ERROR` or `FATAL`.

## Tests

```powershell
mvn test
```

The tests cover UTC timestamp parsing, severity classification, and fixed alert-window assignment.
