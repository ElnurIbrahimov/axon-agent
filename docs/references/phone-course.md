# Phone course (W0.4)

A fixed set of reversible phone tasks run through Axon the way the owner uses it, so a change to the
phone agent (screen reading, taps, approvals, the critic) can be measured before and after.

## What it measures

Per task: passed or not (a device-side check), seconds, steps, input / cached / output tokens,
approvals answered, and whether it stopped on a "Hold to allow" card. The summary adds them up.
The numbers come from Axon's `AxonTurnStats` log line, written at warn level so release builds keep
it (`Log.i` is stripped by R8):

```
AxonTurnStats: conv=1a2b3c4d steps=6 in=41230 cached=30112 out=812 secs=48 asked=2 pending=0 stop=done tools=launch_app,tap,read_window_tree
```

`pending=0` marks the end of a turn; a turn that stops for an approval logs `pending=1` and logs
again when it finishes.

## Running it

1. Install the build under test on the device (the API 36 emulator `axon36`, or the phone).
2. In Axon: Local tools page -> set the automation token. Make a "Course" assistant (deepseek-flash,
   memory and recent chats off) and make it the current one.
3. Turn on Axon's accessibility service.
4. `python tools/phone-course/run_course.py --serial emulator-5554 --token <token>`
   (`--only id1,id2` for a subset, `--package excp.rikkahub` for a release build; the
   activity class keeps the `me.rerere.rikkahub` namespace).

Results go to `tools/phone-course/results.json`.

## Safety

- The prompt goes in through `RUN_CHAT`, which only fills Quick ask; the script taps Send.
- The script answers a plain "Allow" and never a "Hold to allow" card, so nothing is sent, paid or
  deleted. The SMS task asks for a draft and its check reads the draft on screen.
- Settings a task touches are read first and written back after it (`keep`), so a real phone gets
  its own values back; every task also has a cleanup, and the app is force-stopped after each one.
- Tasks that switch the connection off (airplane mode, Wi-Fi) run only with `--allow-offline`,
  meant for the emulator: on the phone they would cut the agent off mid-task.
- Tasks that need an app the device lacks (Messages, Chrome, Contacts) are skipped, not failed.
