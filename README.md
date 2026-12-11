# Group Messenger

A small phone app (an installable web app) for organizing people into groups and sending each
person their own **private** text or email. Nobody in a group sees anyone else's number, email or replies.

## Features
- **Groups**: create color-coded groups. One person can be in several groups.
- **People from your contacts**: load your phone's contacts once (export them as a `.vcf` file from the Contacts app, then open it in the app). After that, **Choose people** shows a searchable checklist, so you tick as many as you like and tap Done. Ticks stay when you search.
- **Text or email**: choose a channel for each send. Each person gets their own message.
- **Personalization**: `{first}` and `{name}` are replaced with each person's name.
- **Templates**: save and reuse common messages.
- **Events**: attach an event name, date/time, location and notes, plus an optional "Add to calendar" link.
- **Flyers**: attach an image. It's shared through Android's share sheet with your text, and the person's number/email is copied for you to paste.
- **History**: a log of who got which message and when. You can finish an incomplete send or reuse a past message.
- **Backup/restore**: everything is stored only on the phone. Use ⚙️ → Download backup now and then.

## How sending works
The app can't send texts by itself in the background (phones don't allow that for web apps). On the
"Sending" screen, tap **Send** next to each person. Your Messages or email app opens with the message ready,
you tap send, then come back. The app tracks who's done.

## Install on Android
1. Open the app's web address in **Chrome**.
2. Tap ⋮ → **Add to Home screen** / **Install app**.

## Files
- `index.html`: the whole app
- `manifest.webmanifest`, `sw.js`, `icons/`: home-screen install and offline support
