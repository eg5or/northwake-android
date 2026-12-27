# Reproduce Android VPN service transitions on the JVM

Run these scenarios from the Android repository root with JDK 21. Gradle resolves its normal build dependencies on the first run. Add `--offline` once they are cached.

```sh
./gradlew --no-daemon --no-configuration-cache -p Scripts/service-tests jvmTest --rerun
```

The runner uses no Android SDK, emulator, root, phone or subscription. It compiles the service and its transaction code into an isolated test project. The Android Gradle project does not include this project or package the test substitutes. Run the normal app unit tests separately.

## What to look for

A single JVM test exercises 22 scenarios in sequence. Each prints a PASS line only after its invariants hold. The Gradle report lives under `Scripts/service-tests/build/reports/tests/jvmTest/`. A failed assertion includes the simulated state and event history. Allow roughly half a minute for the retry delays and compilation.

- A successful hot change preserves the tunnel descriptor. Replaying a request cannot apply it twice. The reload intent carries one opaque ID even for a synthetic 1.2 MB profile with a chained exit.
- A rejected hot change can fall back to a restart. The service restores the previous parameters, subscription set and session timer when a new handle or tunnel fails. If both starts fail, no descriptor or running handle should survive.
- The tests exercise pause, resume, widget favorites and a delayed intent arriving after a disconnect. A cancelled request must leave the active profile in place.
- A blocked simulated native start races with stop, permission revocation, another start and a manual switch. The tests also force a worker to exit before its start returns and just before a reconnect publishes its result.

## Boundaries

The build copies the production service, session clock, reload tickets, transactions and tunnel options into its own build directory. It extracts the status and launch option declarations from their original files. Keep those declaration boundaries in sync if you move a model.

[Scenarios](src/jvmTest/kotlin/ServiceScenariosTest.kt) run with a serial main dispatcher and background workers. [Test doubles](src/jvmTest/kotlin/Fakes.kt) simulate Android services, permissions, descriptors, the widget store, notifications and native calls. They use synthetic IDs and documentation addresses. There is no packet forwarding or reachability probe. Validate a signed build on hardware before drawing conclusions about routing, real JNI timing, power use or system behavior.
