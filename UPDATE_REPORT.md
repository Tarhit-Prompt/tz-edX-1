# Update Report

- **Updated at:** 2027-01-01 09:16:18 +06:00
- **Issue fixed:** Font picker dialog (`FontPickerDialog`) highlight stayed stuck on the previously selected font until the text layer was deselected and reselected.
- **Root cause:** `BottomStripController.kt` skips rebuilding the bottom strip when `nonThemeSig` has not changed (so font or text edits do not rebuild the strip). The `text_font` and `text_case` click listeners captured the stale `textTargets` snapshot from strip-build time instead of reading the live layer state when tapped.
- **Files changed:**
  - `app/src/main/java/com/tzerone/tzphotoedit/ui/BottomStripController.kt`: Added `resolveLiveTextTargets()` inside the `StudioTab.TEXT` branch and updated both `text_font` and `text_case` click listeners to read the live selected `TextLayer` instances from `callbacks.getSelectedLayerIds()`, `callbacks.getProject()`, and `callbacks.getSelectedLayer()` on every tap.
  - `UPDATE_REPORT.md`: Recorded timestamp and update summary.
- **Verification note:** Static source and brace-balance checks passed in the sandbox VM. Full Gradle/Android compile and unit tests were not run because the sandbox VM has no Android SDK, Kotlin compiler, or outbound network access.
