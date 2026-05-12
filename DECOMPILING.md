# Regenerating the YuCheng SDK source

The Python BLE protocol in `ring_collector.py` was derived from
CFR-decompiled Java from the YuCheng Android SDK (package
`com.yucheng.ycbtsdk`, v4.0.5). The decompiled output is not checked in --
regenerate it locally if you need to consult or extend the source.

## Why not commit it

It is third-party reverse-engineered code. Shipping it -- even in a private
repo -- creates unnecessary copyright exposure. The original protocol
knowledge we extracted lives in `ring_collector.py` and (future Kotlin port);
that is original work.

## Requirements

- Java 24+ (`java --version`)
- `cfr.jar` -- https://www.benf.org/other/cfr/
- The YuCheng SDK AAR or APK (extract `classes.jar` from it)

## Command

```
java -jar cfr.jar classes.jar --outputdir decompiled/
```

## Canonical record layouts

The decompiled `com/yucheng/ycbtsdk/core/DataUnpack.java` contains the
authoritative record formats for sensor data (cases 2, 4, 6, 8, 9, 30). The
Python parser mirrors these.
