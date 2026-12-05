---
name: termux-recipes
description: Recipes for running things on the phone on a schedule or from outside Axon, through Termux. Termux's own cron (cronie + termux-services) that survives a reboot with Termux:Boot and writes its results to shared storage for Axon to read; a Termux script that wakes one of the user's Axon jobs with an `am broadcast`; an SSH tunnel kept open in a Termux session. Use when the user asks for "every hour, check …", "when my script finishes, tell Axon", or "reach the service on my server's localhost".
allowed-tools: termux_run_command termux_write_file termux_session_start termux_session_read termux_session_kill read_file schedule_job external_automation_status
---

# Termux recipes

Axon's own jobs can't run shell or network calls while he is away (only what he pinned on a job). These recipes run the work in Termux instead, and hand the result back to Axon. Every step that installs, writes or schedules something is his to approve; say what each one does before you ask.

## 1. Termux cron, kept alive across reboots, results in shared storage

Sources: termux-services README (`pkg install termux-services`, restart the shell, `sv-enable <service>`), Termux's cronie package (service `crond`), Termux:Boot README.

1. **Install cron once.** `termux_run_command("pkg install -y cronie termux-services")`. Then he opens a new Termux session (or restarts Termux) so the service daemon starts.
2. **Turn crond on.** `termux_run_command("sv-enable crond")`.
3. **Let Termux write to shared storage once.** He runs `termux-setup-storage` in Termux himself and taps Allow on Android's dialog. Afterwards `~/storage/shared` is his `/sdcard`.
4. **Write the script.** `termux_write_file` to `~/jobs/<name>.sh`, starting with `#!/data/data/com.termux/files/usr/bin/sh`. It ends by writing its result to `~/storage/shared/Axon/<name>.txt` (one short report, with the time). Make it executable: `termux_run_command("chmod +x ~/jobs/<name>.sh")`.
5. **Schedule it.** `termux_run_command("(crontab -l 2>/dev/null; echo '0 * * * * $HOME/jobs/<name>.sh') | crontab -")` (every hour on the hour; a crontab change asks with a hold, by design).
6. **Survive a reboot.** He installs Termux:Boot from the same place he got Termux (F-Droid or GitHub; the signatures must match) and opens it once. Then `termux_write_file` to `~/.termux/boot/start-services`:
   ```sh
   #!/data/data/com.termux/files/usr/bin/sh
   termux-wake-lock
   . /data/data/com.termux/files/usr/etc/profile.d/start-services.sh
   ```
   and `chmod +x ~/.termux/boot/start-services` (a start-up file: it asks with a hold).
7. **Read the result in Axon.** `read_file("/sdcard/Axon/<name>.txt")`, or `schedule_job(` an Axon job that reads that file and tells him only when something changed.

No cron? `termux-job-scheduler` (Termux:API app plus `pkg install termux-api`) runs a script with `--script ~/jobs/<name>.sh --period-ms 3600000 --persisted true`; since Android 7 the shortest period is 15 minutes.

## 2. Wake one of his Axon jobs from a Termux script

1. He turns External automation on and copies its token himself. The token never goes into a chat, a command or a file you write: he saves it in Termux himself, as the only line of `~/.config/axon/token.key` (you cannot read that file; that is the point).
2. `external_automation_status(` gives `run_job_broadcast`: the exact `am broadcast` line for this phone, with `<JOB_ID>` to fill in and the token read from that file at run time. Put it as the script's last line, with the id of the job he wants to fire (`schedule_job` returns it; the job's page shows it).
3. The job then runs with what he pinned on it. While automations are paused the broadcast is refused. A free-text task (RUN_TASK) never gets pins.

## 3. An SSH tunnel to a service on his server

1. `termux_session_start("ssh -N -L 8080:localhost:80 <user>@<host>")` keeps the tunnel open in a Termux session (key login; never type a password or key into a command). A session always asks, so the tunnel asks once per session.
2. `termux_session_read` shows whether it connected.
3. Reach the service through Termux: `termux_run_command("curl -s http://localhost:8080/<path>")`. Axon's web tool cannot reach localhost.
4. `termux_session_kill` closes it when the task is done.

The card for a simple read of one host offers "Allow <host> for this task". After he holds it, this runs without asking until the task ends: a `termux_run_command` that is a bare `curl` or `wget` GET or HEAD of that host printed to the screen (optionally piped into one `jq`, `head -n`, `tail -n`, `grep` or `wc -l`), run by the app in a clean shell without rc files or redirects. Anything else asks: ssh, any session, a second command, a file written or read, a variable, another host. Replies from those reads don't pause it; anything else since he allowed it does (another command, a web page, another host's reply, a read of his files or a recording), and then it stays paused until he allows it again. Writing curl's, wget's or ssh's config always asks.

## Don't

- Never put a token, password or private key in a command, a script you write or the chat.
- Never use `ssh -R` (it opens his phone to the server) or forward agent keys.
- Don't schedule anything more often than he asked; every run wakes his phone.
