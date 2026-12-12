# Goals

Novels is a personal Android app for downloading web novels and public-domain
books from the sites it supports, keeping them as files in a folder the user
picks, and reading them: on screen, or aloud with the phone's text-to-speech.
It can translate novels (Vietnamese sites among them) through Claude, and
ask for pictures of the chapters being read. It is built for one reader, its owner,
and installs from the landing page's download button; it updates itself.

## What it must never cost its user

- **Their library.** Chapters are never lost or silently left holding the
  wrong text. The folder may hold the user's other files too, and the app
  never touches those.
- **Their money.** Translation is paid per chapter. A novel is never
  translated or downloaded twice by mistake, and the glossary of names is
  paid work that cannot be rebuilt.
- **A way out.** The app never reaches a state it cannot leave, and a
  migration never drops data: it runs once, on the only copy there is.

## What it values

- Real pages over guesses: every site adapter is judged against pages captured
  from that site.
- Plain words for the reader: explanations in the app say what happens to
  them, without technical terms.
- Releases that stay safe: every change is built and tested before it ships,
  and a failed build leaves the last release in place.
