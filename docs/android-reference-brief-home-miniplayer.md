# Reference brief — Android Home + mini player / bottom navigation

Written 2026-12-24 before coding, per the reference-first method: no UI work
from a vague adjective ("make it nicer"); concrete decisions extracted from
real references, adapted to this Rust/egui stack.

## Screen

- Product and screen: Aeri (ytm-rs) Android, phone layout (<840 pt) — Home
  feed, the phone player bar (mini player), and the bottom navigation.
- Job of these surfaces, in one sentence: Home gets a song playing in two
  taps; the mini player keeps the current song visible and controllable
  without leaving the page; the bottom bar is the one-thumb map of the app.
- "Nicer / less AI-slop" translated into concrete decisions: phone density
  instead of desktop density (cards sized for 360 pt, not 180 pt desktop
  cards), one scrolling chip row instead of a wrapped block, no desktop
  scroll arrows eating the shelf header on a touch screen, 48 pt touch
  targets everywhere on the bar, and enough title room in the mini player
  that a song name is readable instead of truncated to a stub.

## References

### 1. YouTube Music (Android) — parity benchmark

- Link: https://dev.igeeksblog.com/youtube-icons-symbols-meaning/ (mini
  player anatomy) and the app itself.
- Taken: mini player sits directly above the bottom tabs on every page;
  thumbnail left, title/artist next, transport right; swipe on the bar
  changes track (already have bar_swipe); Home is mood chips in one
  horizontally scrolling row over shelves of square cards with a peek of
  the next card; Search lives in the bottom bar for one-thumb reach.
- Not taken: the three-tab bar (Home/Search/Library). Aeri keeps five
  (Home/Search/Library/Downloads/Settings) because Downloads and Settings
  are first-class here and the five-tab bar is proven on the user's Redmi.
  No Samples/Upgrade tabs, no cast button in the mini bar (cast lives in
  Now Playing).
- License: pattern inspiration only; no assets or code copied.

### 2. Spotify (Android) — best-in-category feel

- Link: https://www.androidpolice.com/2021/07/28/spotify-is-getting-a-redesigned-mini-player-ui-with-a-more-modern-look/
- Taken: the mini player reads as one floating rounded card separated from
  the tab bar, tinted by the cover (Aeri's floating bar + cover wash
  already does this — keep, and give the title room to breathe inside it);
  progress belongs to the card's edge; dark quiet frame so cover art is the
  color; bottom tabs icon-over-label with a clear selected state.
- Not taken: Spotify green, its exact two-button mini bar (like + play).
  Aeri keeps play/next/PiP because PiP/mini-player is a restored Android
  feature; the title room is won back from margins and density instead of
  by removing a control. No gradient tab-bar fade (the bar must stay solid
  and legible over scrolling shelves).
- License: pattern inspiration only.

### 3. 21st.dev community components — component patterns

- Link: https://21st.dev/community/libraries and
  https://21st.dev/@ravikatiyar162/components/music-player-card
- Taken: dock/tab-bar pattern language — a contained pill indicator for
  the selected destination, consistent icon size and label size across
  items, press feedback inside the pill rather than a ripple; music-player
  card anatomy — cover, two-line text block, one dominant circular play
  control, secondary controls quieter.
- Not taken: glassmorphism/liquid-glass surfaces, magnification docks,
  spinning vinyl, ambient glow. On a low-end phone in egui those read as
  decoration and cost frames; Aeri's identity is its theme system and
  cover-derived color, not glass.
- License: public preview only. No component code reused, so no license
  obligation; rights on 21st.dev stay with each author and some items are
  premium — re-check before any future code reuse.

## This product's version

- Identity that must survive: Aeri theme system (30 themes, accent color,
  floating bar), Indonesian UI, cover art as the color source, five-tab
  bottom navigation proven on the Redmi, Back order and background
  playback untouched.
- Layout and hierarchy decisions:
  - Home chips: one horizontally scrolling row on a phone (wrapped rows
    push the first shelf below the fold), chip touch height 48 pt.
  - Shelf cards on a phone: 148 pt square (two cards + peek at
    360 pt) instead of the desktop 180 pt (1.7 cards, no peek rhythm).
  - Shelf header on a phone: no ‹ › arrows (swipe is the gesture; arrows
    are desktop furniture stealing 68 pt of title room), ⋮ hide menu
    stays, heading 20 pt instead of 24, tighter vertical rhythm
    (18 pt above / 10 pt below instead of 26/12).
  - Home empty state: icon + heading + hint + Explore action, matching
    the feed-ended card, instead of a lone dim label in a void.
  - Mini player: play/next/PiP all 48 pt targets (next/PiP were 44),
    cover 44 pt, tighter side padding so the title gains room at 360 pt;
    play stays the one dominant accent circle, next/PiP quiet.
  - Bottom navigation: 64 pt tall (unchanged, proven), icon 24 pt,
    label 12 pt, selected pill widened to the item's room, unselected
    items raised in contrast so labels stay readable over shelves.
- Color roles: theme accent only for selected pill, play circle, and
  progress; text/text_dim for the rest; cover wash tints the bar. No new
  colors, no gradient decoration.
- Type scale and density: shelf heading 20 semibold (phone), mini title
  14.5 semibold / artist 12.5, nav label 12. Density is phone density:
  more music per screen, still 48 pt targets.
- Motion and interaction: existing arrive/stagger and bar swipe kept;
  press states fill the pill/circle. No new animation.
- Stack adaptation: all of this is egui painting/layout gated on
  `phone_nav` (Android, <840 pt); desktop layout and themes unchanged.
  No React, no new dependency.

## Check before calling it done

- Phone screenshot compared against the references: emulator smoke
  screenshot + the user's Redmi checklist (emulator green is not phone
  proof).
- Desktop: unchanged by construction (phone-gated), clippy/test in CI.
- Antislop checks: no generic gradient/glass, hierarchy from size and
  spacing, every visual decision above has a one-line reason.
- Remaining visual gap, named concretely: mini-player title room is still
  narrower than Spotify's two-button bar (three controls kept on
  purpose); Home shelves still lack YTM's per-shelf strapline artwork on
  most shelves; no cover-tinted chip row. Next round candidates, in that
  order.

## Open UI pass: press-and-settle (2026-12-24)

Interaction references from Open UI (21ar/open-ui; no license file, so
patterns studied and implemented originally, no assets or snippets):

- YouTube Music entry 1311556708 (tab switch): selection commits on tap,
  the indicator transitions instead of teleporting, anchors stay fixed,
  cancellation is separate from activation.
- Queue entry 1436629275 (bottom mini player morph): a mini-player
  button answers a tap with a springy scale-down/scale-up and settles
  back to a stable resting state; remove overshoot for reduced motion.

Applied to the phone chrome only: the bottom-nav selected pill travels
to its item (0.32 s, retargets mid-flight on fast taps, label commits
at once); nav icons, mini-player play/next/PiP, and the song area ease
their press states in and out (0.18 s) so a cancelled press settles
back instead of snapping. All timing goes through theme::anim /
theme::anim_bool, so the user's animation-speed setting and Off apply.
Hit rects (48 pt targets, 64 pt nav items), accessible names, focus
rings, bar swipe, long-press Search, and Back order are unchanged.
Not taken: YTM's mood-chip background hue shift (fights the theme
identity), Queue's floating plus burst (no queue-add action here), a
shared-element mini-player morph (egui has none; press/settle on the
bar is the closest working equivalent, gap reported not stubbed).
