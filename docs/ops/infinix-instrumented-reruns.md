# Infinix X6885: the one failure and two timeouts, rerun one by one (2026-11-28)

On 26 November the instrumented suite on the Infinix X6885 (XOS, Android 16) ended 170 passed, 1 failed, 9 skipped,
with two more tests not finishing in 5 minutes (launch checklist, section J). On 28 November each was rerun **alone**,
with a 10-minute limit, the same debug build of the current source (`c2e53f4`) and a local backend over
`adb reverse`, with the phone's own log recorded for the same minutes. No setting on the phone was changed; the
owner's Xiaomi was not touched. Script: one `am instrument -e class <Class#method>` per test, the screen woken every
minute.

## Verdict

| Test | 26 Nov | Alone, 28 Nov | What the phone's log shows | Verdict |
|---|---|---|---|---|
| `DeviceFactDeviceTest.theGeofenceEvaluatorProducesACrossingThatRunsARule` | Failed (rule ran after the 30 s wait) | **Passed in 1.4 s**. With its class, as on 26 Nov: **failed again** | Alone: Cirava never frozen. With its class: XOS froze Cirava **0.1 s** after the test started and released it 140 s later; the local server received nothing from the phone in between; the 30 s wait ended the moment the process could run again | **Device environment.** Not an app defect: the same code passes in 1.4 s when not frozen |
| `AndroidLocationDataSourceTest.updates_withPermission_registersReleasesAndDeliversHonestSamples` | Did not finish in 300 s | **Passed**, but in **325 s** for a test capped at 90 s | Frozen 3 s after the test started, for 317 s; on release, the test's own 90 s timer expired at once ("sample=none within 90000ms") | **Device environment.** The test's own bounded wait cannot take 325 s unless the process is stopped from outside |
| `ContinuousSharingDeviceTest.theServiceStartsOnlyFromAVisibleAppKeepsCollectingInTheBackgroundAndStopsOnStop` | Did not finish in 300 s | **Passed**, but in **592 s** for waits that add up to about 100 s | Cirava's location foreground service started (allowed, app on top); **5 s later XOS froze the whole app, foreground service included, for 583 s**. Cirava's process wrote no log line at all in that time | **Device environment, with a product consequence** (below) |

None of the three is an application defect. No test was changed or weakened.

## The product consequence

XOS's power manager (`Usf_Hiber`) froze Cirava **while its location foreground service was running**. Android itself
lets a foreground service run; this phone's manufacturer layer does not, unless the app is allowed to run in the
background in the phone's settings. So on this Infinix, as shipped:

- **Continuous sharing can stop** a few seconds after Cirava leaves the screen, even with its notification showing.
  The person watching sees the age of the last position grow (by design, Cirava never shows an old position as live).
- **Place arrivals and automations evaluated on the phone** wait until Cirava runs again.
- Whether pushes reach a frozen Cirava on this phone is **not measured yet** (on the Xiaomi, a push reached a frozen,
  locked, dozing Cirava in 4.7 s). Section H of the two-phone plan measures it.

This is exactly what rows B3 and H of `two-phone-test-plan.md` measure with a real person; it is listed for testers in
the launch checklist (section F). Cirava cannot exempt itself, and nobody's phone setting is changed for them.

## The log, filtered

Only Cirava's own lines, the freezer's lines about Cirava (uid 10005) and the test runner's lines; times are the
phone's (PKT). Other apps' lines are left out.

```
### geofence
start 2026-11-28T02:15:15Z
end 2026-11-28T02:15:21Z
exit 0
seconds 6
pass 1 fail 0 skipped 0
11-28 07:15:18.140 ActivityManager: Start proc 19227:com.cirava.app/u0a5 for added application com.cirava.app
11-28 07:15:20.321 TestRunner: started: theGeofenceEvaluatorProducesACrossingThatRunsARule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:15:21.736 TestRunner: finished: theGeofenceEvaluatorProducesACrossingThatRunsARule(com.cirava.app.data.automation.DeviceFactDeviceTest)

### locupdates
start 2026-11-28T02:15:22Z
end 2026-11-28T02:20:47Z
exit 0
seconds 325
pass 1 fail 0 skipped 0
11-28 07:15:24.938 ActivityManager: Start proc 19330:com.cirava.app/u0a5 for added application com.cirava.app
11-28 07:15:26.988 TestRunner: started: updates_withPermission_registersReleasesAndDeliversHonestSamples(com.cirava.app.data.location.AndroidLocationDataSourceTest)
11-28 07:15:29.933 Usf_Hiber/appStateMachine: uid:10005 enter FrozenState
11-28 07:15:29.937 Usf_Hiber/stateManager: freeze uid: 10005 com.cirava.app costTime=3ms ,last unfreeze invalid
11-28 07:20:47.212 Usf_Hiber/appStateMachine: uid=10005, pkg=com.cirava.app, transition from Frozen to Running, reason=activity
11-28 07:20:47.212 Usf_Hiber/appStateMachine: uid:10005 exit FrozenState
11-28 07:20:47.248 Usf_Hiber/stateManager: unfreeze uid: 10005 com.cirava.app pids:[19330]  reason:activity   cpninfo: costTime=1ms ,last freeze 317s ago
11-28 07:20:47.268 System.out: CIRAVA-LOCATION branch=Precise sample=none within 90000ms
11-28 07:20:47.269 TestRunner: finished: updates_withPermission_registersReleasesAndDeliversHonestSamples(com.cirava.app.data.location.AndroidLocationDataSourceTest)

### continuous
start 2026-11-28T02:20:48Z
end 2026-11-28T02:30:44Z
exit 0
seconds 596
pass 1 fail 0 skipped 0
11-28 07:20:50.220 ActivityManager: Start proc 19922:com.cirava.app/u0a5 for added application com.cirava.app
11-28 07:20:52.288 TestRunner: started: theServiceStartsOnlyFromAVisibleAppKeepsCollectingInTheBackgroundAndStopsOnStop(com.cirava.app.data.location.cloud.ContinuousSharingDeviceTest)
11-28 07:20:55.081 ActivityManager: Background started FGS: Allowed [callingPackage: com.cirava.app; callingUid: 10005; uidState: TOP …]
11-28 07:21:00.349 Usf_Hiber/appStateMachine: uid:10005 enter FrozenState
11-28 07:21:00.353 Usf_Hiber/stateManager: freeze uid: 10005 com.cirava.app costTime=5ms ,last unfreeze 13s ago
11-28 07:30:43.922 Usf_Hiber/stateManager: unfreeze uid: 10005 com.cirava.app pids:[19922]  reason:activity   cpninfo: costTime=51ms ,last freeze 583s ago
11-28 07:30:43.922 Usf_Hiber/appStateMachine: uid=10005, pkg=com.cirava.app, transition from Frozen to Running, reason=activity
11-28 07:30:43.925 Usf_Hiber/appStateMachine: uid:10005 exit FrozenState
11-28 07:30:44.660 TestRunner: finished: theServiceStartsOnlyFromAVisibleAppKeepsCollectingInTheBackgroundAndStopsOnStop(com.cirava.app.data.location.cloud.ContinuousSharingDeviceTest)

### devicefact-class
start 2026-11-28T02:31:28Z
end 2026-11-28T02:33:58Z
exit 0
seconds 150
pass 4 fail 1 skipped 0
11-28 07:31:31.255 ActivityManager: Start proc 21536:com.cirava.app/u0a5 for added application com.cirava.app
11-28 07:31:32.517 TestRunner: started: arrivingAtASavedPlaceRunsAPlaceRule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:33.938 TestRunner: finished: arrivingAtASavedPlaceRunsAPlaceRule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:33.943 TestRunner: started: leavingDrivingAlsoRunsAStopsDrivingRule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:34.910 TestRunner: finished: leavingDrivingAlsoRunsAStopsDrivingRule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:34.913 TestRunner: started: aDrivingTransitionLeavesThisPhoneAndRunsARuleOnTheServer(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:35.822 TestRunner: finished: aDrivingTransitionLeavesThisPhoneAndRunsARuleOnTheServer(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:35.828 TestRunner: started: thisPhoneCannotPublishAFactTheServerProduces(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:36.163 TestRunner: finished: thisPhoneCannotPublishAFactTheServerProduces(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:36.167 TestRunner: started: theGeofenceEvaluatorProducesACrossingThatRunsARule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:31:36.271 Usf_Hiber/appStateMachine: uid:10005 enter FrozenState
11-28 07:31:36.274 Usf_Hiber/stateManager: freeze uid: 10005 com.cirava.app costTime=3ms ,last unfreeze 52s ago
11-28 07:33:56.292 Usf_Hiber/appStateMachine: uid=10005, pkg=com.cirava.app, transition from Frozen to Running, reason=activity
11-28 07:33:56.292 Usf_Hiber/appStateMachine: uid:10005 exit FrozenState
11-28 07:33:56.292 Usf_Hiber/stateManager: unfreeze uid: 10005 com.cirava.app pids:[21536]  reason:activity   cpninfo: costTime=3ms ,last freeze 140s ago
11-28 07:33:56.423 TestRunner: failed: theGeofenceEvaluatorProducesACrossingThatRunsARule(com.cirava.app.data.automation.DeviceFactDeviceTest)
11-28 07:33:56.451 TestRunner: finished: theGeofenceEvaluatorProducesACrossingThatRunsARule(com.cirava.app.data.automation.DeviceFactDeviceTest)

```
