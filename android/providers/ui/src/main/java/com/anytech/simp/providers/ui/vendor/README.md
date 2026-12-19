`OcclusionCalculator.kt` is adapted from
https://github.com/8crsk/openclaw-android at
`5ef37c882ad9b0831220856df0c942e2db93fd61` (MIT).

SIMP adaptations to `OcclusionCalculator.kt`:
- Uses 64-bit `Long` area arithmetic to avoid integer overflow on large bounds.
- Ignores zero-area occluders before subtraction.
- Includes `IntBox.clipTo` and `IntBox.centerX/centerY` helpers in the same unit.

The MIT license text is bundled in UI APKs at
`assets/licenses/openclaw-android.txt`.

Design lessons also informed by reading (without copying source files):
- `mobile-dev-inc/Maestro` (`7c7f4bc7affc80020b6fa14389fe23415c7530da`,
  Apache-2.0): `insideWebView` bypass for false `isVisibleToUser == false`
  reporting and API 26+ `isShowingHintText` / `hintText` separation (re-expressed
  directly in SIMP's single-pass JSON snapshot builder without gRPC/XML/reflection).
- `pluginslab/android-agent-bridge` (`28113d25b9e67b93b24b00e2329b5b4e25cf9b9b`,
  MIT): separating action/node dispatch from the service class while replacing its
  single global `NodeRegistry` with a bounded LRU snapshot cache and fixing
  `lastEventTime` initialization so `ui.wait { state: "idle" }` never settles
  falsely before observing a quiet window.
