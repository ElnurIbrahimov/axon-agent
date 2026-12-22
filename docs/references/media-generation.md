# Media generation (agent tools + gallery)

The assistant can generate images and videos through the models your providers already
expose. Three built-in tools:

- `generate_image` - text-to-image. The prompt runs on the assistant's image model
  (Settings -> the media/model pickers); the result is saved through the shared
  `GeneratedMediaStore` and rendered as an inline card in chat as well as in the gallery.
- `edit_image` - image + instruction (inpaint/edit) on providers that support it.
- `generate_video` - text-to-video (or image-to-video with a source image). Video jobs are
  asynchronous: the tool returns a task id immediately, a WorkManager poller
  (`VideoGenPollWorker`: every 45 s for about 40 minutes, then every 15 minutes, for a day)
  drives the job to a terminal state, downloads the artifact into the gallery, and posts a
  notification. `video_generation_status` reports progress on demand.

All three are approval-gated by default (`ALWAYS_ASK`), and the media providers
(OpenAI/Google/Claude/AICore/Codex/Grok for images; MiniMax/Aliyun/Volcengine for video)
are configured where you already configure models. Provider credentials for the video
module live in the encrypted store (`video_gen`), never in plain preferences.

Notes:

- A generated file is written once by `GeneratedMediaStore` (gallery row + file); chat
  cards reference the same file, so nothing is duplicated.
- Video polling survives app restarts (WorkManager) and waits while the phone is offline. Only
  the provider's own verdict fails a paid job. After a day without one the app stops asking and
  says so; "Check again" on that notice (or `check_again` in chat) asks for another day.
- A finished video that cannot be saved (no space, over 256 MB, a download that fails) is
  announced at the first failed try, with the reason and the provider's link; the app goes on
  trying every 15 minutes, and "Video ready" replaces the notice once the file is here.
- Images render inline below the message text and above citations; videos open through the
  system player from the gallery.
