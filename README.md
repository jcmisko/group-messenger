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

## Android app (recommended)
The Android app adds what a web page can't do:
- **Choose people** shows your phone's contacts directly, always up to date, with checkboxes.
- **Send all automatically** texts each person privately from your own number. Sent texts also show in your Messages app.
- **Send flyer** opens Messages with the person, the image and the text already filled in.
- **Share from other apps**: in any app (for example your gratitude list), tap Share → Group Messenger, then pick groups.

**Install / update:** on your phone, open the repo's **Releases** page, download `GroupMessenger.apk`, and open it.
Android will ask you to allow installs from Chrome (or Files) the first time. New versions install over the old one and keep your data.
Every push to `main` builds a new version automatically (see `.github/workflows/android.yml`).

## Browser version
`index.html` also works on its own in Chrome. There, contacts come from an exported `.vcf` file, and
you tap **Send** next to each person, which opens your Messages or email app with the message ready.

## Files
- `index.html`: the whole app
- `manifest.webmanifest`, `sw.js`, `icons/`: home-screen install and offline support for the browser version
- `android/`: the Android app, which shows `index.html` and adds contacts, texting and sharing
