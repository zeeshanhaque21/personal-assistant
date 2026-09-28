# Note Buddy companion: design

Calm, fast, private.
Glassmorphism on a slow aurora, with legibility first: every text pair below meets WCAG AA.
Material 3 is the base; shapes, type, color and surfaces are customized so it does not look stock.
Theme follows the system (dark and light are both first-class).

## Tokens

All tokens live in `app/src/main/kotlin/app/notebuddy/ui/theme/`.

### Color (`Color.kt`)

| Token | Dark | Light | Use |
|---|---|---|---|
| backdropBase | `#090B11` | `#EDEFF6` | Window color under the aurora |
| aurora | `#4F4FC9` `#12877F` `#9C4068` at 62% | `#B9BBFF` `#9EE2D4` `#FFC7B3` at 85% | Three drifting radial fields |
| glassFill (cards) | `#161926` at 66% | white at 62% | Frosted cards, no blur |
| glassBarTint | `#10131D` at 72% | `#F7F8FC` at 80% | Tint over real blur (bars, sheets, player) |
| glassEdge | white 16% to 4% | white 95% to 35% | 1 dp vertical-gradient edge highlight |
| textPrimary | `#F2F3F8` | `#11131B` | Body and titles |
| textSecondary | `#B3B8C8` | `#4A4F61` | Meta, captions, unplayed transcript words |
| accent | `#AEB5FF` | `#4640C2` | Primary buttons, links, active states (restrained) |
| onAccent | `#12143A` | `#FFFFFF` | Text on accent |
| success / warning / danger / info | `#7FE0B6` `#F4C57A` `#FF9E9E` `#8FCBFF` | `#0A6A49` `#855400` `#B0261C` `#0A5FA8` | Status chips and messages |

Speaker palette (8 voices, always paired with a text label and an avatar number or initial, so color is never the only cue):

| Speaker | Dark | Light |
|---|---|---|
| 1 iris | `#AEB5FF` | `#4640C2` |
| 2 teal | `#6FE0CC` | `#0A7064` |
| 3 amber | `#F4C57A` | `#855400` |
| 4 rose | `#FF9FBB` | `#AC2D5A` |
| 5 sky | `#8FCBFF` | `#0A5FA8` |
| 6 lime | `#BBE36E` | `#4A700A` |
| 7 coral | `#FFAB8C` | `#A3401B` |
| 8 orchid | `#E2A8FF` | `#8531B3` |

### Type (`Type.kt`)

Manrope variable (bundled, SIL OFL 1.1), weights 400 to 800 via font variation.
Tabular figures (`tnum`) for timers, percentages and durations.

| Role | Size / line | Weight |
|---|---|---|
| displaySmall (welcome headline) | 32 / 38 | 800, -0.02 em |
| headlineMedium (screen titles) | 26 / 32 | 800 |
| headlineSmall (note title) | 23 / 30 | 700 |
| titleLarge / Medium / Small | 20 / 26, 16 / 22, 14 / 20 | 700 |
| Transcript body | 17 / 28 | 500 |
| bodyLarge / Medium / Small | 16 / 24, 14 / 20, 12 / 16 | 500 |
| labelLarge / Medium / Small | 14 / 20, 12 / 16, 11 / 14 | 700 |

### Spacing and radii (`Theme.kt`)

Spacing: 4, 8, 12, 16, 20, 24, 32, 40 dp; screen gutter 20 dp.
Radii: 14 (rows, fields 16), 20 (wells, snackbar), 26 (cards), 32 dp (bars, sheets, player); pills and buttons fully round.
Touch targets: 48 dp minimum everywhere (pills keep a 36 dp visual inside a 48 dp target); primary buttons 52 dp tall.

### Glass recipe (`ui/glass/Glass.kt`)

- Blurred surfaces (top bars, tab bar, sheets, snackbar, player): `Modifier.frostedBlur(shape)` = clip, then Haze `hazeBlur(HazeInput.Sources(state))` with radius 18 dp (24 dp for sheets and player), tint `glassBarTint`, noise 0.06 dark / 0.04 light, then the 1 dp edge highlight.
- Sources: the aurora is `hazeSource(zIndex 0)`; each screen's scrolling content is `hazeSource(zIndex 1)`, so bars refract the live list.
- Cards: `Modifier.glassSurface()` = two soft drop shadows (24 dp at y+10, 4 dp at y+1), translucent fill, a faint top sheen, the edge highlight.
  Cards skip real blur on purpose: the only thing behind them is the aurora, which is already a soft gradient, so blur would cost GPU and change nothing visible.
- Aurora: three radial fields on 90 s Lissajous paths, updated at 5 fps (the drift is about 1 px per frame at that rate) and paused whenever the window is not drawing; static when animations are off.

### Motion

Springs for navigation (MediumLow stiffness), sheets (damping 0.86) and the word highlight (stiffness 900).
Card to note detail is a shared-bounds container transform with a glass fill that fades as it settles.
Status dots pulse only while work is in progress.
When the system animator scale is 0, every transition becomes instant, the aurora stops and the shared transform is skipped.

## Contrast (WCAG 2.x, computed)

Method: alpha-composite each surface over the worst backdrop (every aurora peak, the blob overlap and the bare base), then take the minimum ratio.
"Bar, realistic" assumes the brightest content under a bar is spread to at most 60% by the blur (true for 18 dp and above).
"Bar, worst" assumes a full-strength bright pixel directly behind the text, which the blur makes unlikely; it is listed so nobody over-trusts the realistic number.
Script: the Python in the UX agent's session; re-run it after changing any token.

| Theme | Pair | Color | On card | Bar, realistic | Bar, worst |
|---|---|---|---|---|---|
| Dark | Primary text | `#F2F3F8` | 11.57 | 12.18 | 7.07 |
| Dark | Secondary text | `#B3B8C8` | 6.48 | 6.82 | 3.95 |
| Dark | Accent | `#AEB5FF` | 6.63 | 6.98 | 4.05 |
| Dark | Success | `#7FE0B6` | 8.08 | 8.51 | 4.94 |
| Dark | Warning | `#F4C57A` | 8.01 | 8.43 | 4.89 |
| Dark | Danger | `#FF9E9E` | 6.49 | 6.84 | 3.97 |
| Dark | Info | `#8FCBFF` | 7.42 | 7.81 | 4.53 |
| Light | Primary text | `#11131B` | 15.36 | 13.50 | 11.34 |
| Light | Secondary text | `#4A4F61` | 6.74 | 5.92 | 4.98 |
| Light | Accent | `#4640C2` | 6.28 | 5.52 | 4.63 |
| Light | Success | `#0A6A49` | 5.49 | 4.82 | 4.05 |
| Light | Warning | `#855400` | 5.33 | 4.68 | 3.94 |
| Light | Danger | `#B0261C` | 5.54 | 4.87 | 4.09 |
| Light | Info | `#0A5FA8` | 5.41 | 4.76 | 4.00 |

Speakers on cards: dark 6.63 to 8.75, light 4.82 to 6.28 (all at least 4.5).
Status chip text on its own tinted fill: dark 4.97 to 5.85, light 4.65 to 6.28.
Buttons: onAccent on accent 9.14 dark, 7.57 light.
Speaker avatars (label on solid speaker fill): at least 9.64 dark, 5.81 light.
Tab bar labels (realistic): selected 8.68 dark / 11.71 light, unselected 6.82 / 5.92.
Colored text under bars is limited to large or bold labels; body text under bars uses primary text only.

## Components

In `ui/components/` and `ui/glass/`:
- `GlassCard`, `glassSurface`, `frostedBlur`, `GlassWell`, `AuroraBackdrop`
- `GlassTopBar`, floating `TabBar` (in `NoteBuddyRoot.kt`), `SheetHost` and `SheetTitle` (in-window sheets so they can blur the live screen), `GlassSnackbar` via `LocalMessenger`
- `PrimaryButton`, `SecondaryButton`, `QuietButton`, `GlassIconButton`, `Pill`, `GlassTextField` (label, supporting and error text, password reveal), `SwitchRow`, `ActionRow`, `NoteBuddyProgressBar`, `SectionLabel`, `MessageState` (empty, error and offline states)
- `StatusChip` and `DisplayStatus` (on device, transferring, queued, transcribing, labeling speakers, ready, failed), `StatusDot`, `SpeakerAvatar`, `RecordingPill`, `DeviceGlyph` (drawn Note Buddy)
- Note detail: `Waveform` (streams the WAV once, 8/16/24/32-bit PCM and float, colored by speaker), `PlayerState` (MediaPlayer as Compose state), `TurnBlock` (speaker turn with animated word highlight and tap-to-seek)

## Screens

| Screen | Dark | Light |
|---|---|---|
| Onboarding: welcome | [dark](screenshots/onboarding-welcome-dark.png) | [light](screenshots/onboarding-welcome-light.png) |
| Onboarding: permissions | [dark](screenshots/onboarding-permissions-dark.png) | [light](screenshots/onboarding-permissions-light.png) |
| Onboarding: pair (permission gate) | [dark](screenshots/onboarding-pair-dark.png) | [light](screenshots/onboarding-pair-light.png) |
| Home | [dark](screenshots/home-dark.png) | [light](screenshots/home-light.png) |
| Note detail | [dark](screenshots/note-dark.png) | [light](screenshots/note-light.png) |
| Note detail, failed | [dark](screenshots/note-failed-dark.png) | [light](screenshots/note-failed-light.png) |
| Device | [dark](screenshots/device-dark.png) | [light](screenshots/device-light.png) |
| Settings | [dark](screenshots/settings-dark.png) | [light](screenshots/settings-light.png) |
| About | [dark](screenshots/about-dark.png) | [light](screenshots/about-light.png) |

Final shots are from the Galaxy Note 10+ (the Pixel 7 Pro became off limits to agents); earlier Pixel 7 Pro dark shots are kept in `screenshots/pixel/` for reference.
200% font scale (dark): [home](screenshots/home-font200.png), [note detail](screenshots/note-font200.png), [welcome](screenshots/onboarding-welcome-font200.png).
Issues found and fixed at 200%: the processing banner title wrapped mid-word (backlog moved to the caption line, percent moved beside the stage label), note card time was squeezed by the status chip (card header is a FlowRow), speaker avatar letters overflowed their circles (glyph sized in dp, the badge is decorative), and the player's "0:00 / 1:01" wrapped (elapsed and total now sit under the ends of the waveform).

## Home list details

- Day groups use the local wall-clock date (`Format.groupByDay`, unit tested for midnight, DST fall-back and spring-forward days, a UTC+5:30 zone and a UTC vs local split); "Today" refreshes at midnight and on resume.
  An apparent Today/Yesterday flip between two screenshots one minute apart was the demo backend regenerating its notes relative to the process start time (one run started before midnight), not a grouping bug.
- The floating tab bar sits on a gradient of the backdrop color (0% to 78% to 96%), so list content dissolves under and below it instead of colliding with the gesture handle; the bar still blurs the live content, not the scrim.
- The filter row starts with an "All" chip, marks the selected chip with a check (not only color), and fades its edges when it can scroll that way.

## TalkBack

Audited from the accessibility tree (uiautomator dumps of onboarding, Home and note detail with animations off).
A live swipe-through was attempted but not possible from a script: Samsung TalkBack opened its first-run tutorial and ignored injected swipe gestures, so spoken output and focus movement are unverified by ear.
Found and fixed:
- Note cards and the Home device row read only a fragment (a child content description replaced the merged text, dropping the title); each now has one full description, title first, and keeps its click action.
- Speaker, tag and add-tag pills were announced as checkboxes; they are buttons now (filters stay toggles).
- Speaker avatar letters were read aloud next to the name; the badge is now hidden from TalkBack.
- The overlaid top bars came after the full-screen list in traversal; top bars are now traversal index -1, the tab bar +1.
No unlabelled controls were found in the three flows.

## Device differences (Pixel 7 Pro vs Galaxy Note 10+)

- The Note 10+ runs at an override of 720x1520 at 280 dpi (physical 1440x3040), so screenshots are 720 wide; the layout is the same in dp as on the Pixel (411 dp wide on both).
- Backdrop blur renders on both (Android 17 and Android 12, both RenderEffect); on the Note 10+ the light theme shows content faintly through the tab bar as intended.
- Curved edges: the 20 dp gutter keeps card edges and text clear of the curve; nothing was clipped at the sides.
- Both use gesture navigation; the player and tab bar insets looked correct on both.

## Accessibility

- TalkBack: every icon button has a label; cards merge into one announcement with an "Open note" action; the waveform is a seekable progress bar (`setProgress`); each transcript turn has a "Play from here" custom action because tapping individual words is not accessible; pairing steps are polite live regions.
- Font scaling: layouts use FlowRow and wrapping text instead of fixed heights.
- Edge to edge: transparent system bars, content padded by status, navigation and IME insets; the player docks flush to the bottom with the gesture inset inside the glass.

## Known gaps

- Not exercised on a device: the live pairing passkey step with a real Note Buddy, the share sheet, TalkBack by ear (see above), and the shared-element card-to-detail transition (screens were reached via debug deep links, so the animation itself is unverified).
- Cold-start debug deep links occasionally lose the route; delivering it again via `onNewIntent` is reliable (QA-only path).
- Predictive back animations are not implemented (system back works everywhere).
- The demo audio is synthesized tone bursts aligned to word timings, generated on first launch (16 kHz, 16-bit mono, the device's format), instead of shipped WAV assets: realistic 13 s to 61 s durations with perfect word alignment would not fit the 200 KB asset budget.
- `material-icons-extended` makes the debug APK large; enable R8 for release.
- No cloud backup: notes live only in local app storage (GitHub sync was removed on 2026-09-26); Google Drive sync is tracked in issue #6.
