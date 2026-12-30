# Google sign-in assets

The Google CTA follows the [Google Identity branding guidelines](https://developers.google.com/identity/branding-guidelines), reviewed on 2026-10-07 (page updated 2026-07-07).

- `composeResources/drawable/google_sign_in_g.png` is the unmodified current gradient logo downloaded from the [official Google branding asset](https://developers.google.com/static/identity/images/g-logo.png). It is displayed with preserved aspect ratio and no tint.
- `composeResources/drawable/google_drive_logo.png` is the unmodified 128 px (64 dp at 2x) Google Drive logo linked from the [Google Drive branding guidelines](https://developers.google.com/workspace/drive/api/guides/branding) ([asset](https://www.gstatic.com/images/branding/productlogos/drive_2026/v2/web-64dp/logo_drive_2026_color_2x_web_64dp.png)), reviewed on 2026-12-10. The guidelines need no pre-approval and allow resizing only; the logo is shown untinted on a white tile beside the larger Tallybook mark to say where backups are stored.
- `composeResources/font/google_sans_medium.ttf` is a subset (made on 2026-12-29) of the Google Sans Medium font served by the [Google Fonts CSS endpoint](https://fonts.googleapis.com/css2?family=Google+Sans:wght@500&display=swap), through `fonts.gstatic.com`. It is used only for the Google CTA. It keeps Basic Latin, Latin-1 Supplement, Latin Extended-A and common punctuation, the default layout features (including kerning and ligatures) and the name records other than the two stylistic-set labels; glyph metrics are unchanged. The license declares no Reserved Font Name. To regenerate it from the original download:

  ```
  uvx --from fonttools pyftsubset original.ttf --unicodes="U+0020-007E,U+00A0-00FF,U+0100-017F,U+2010-2015,U+2018-201F,U+2022,U+2026,U+2032-2033,U+2039-203A" --name-IDs="*" --name-languages="*" --name-legacy --notdef-outline --no-prune-unicode-ranges --output-file=google_sans_medium.ttf
  ```
- `composeResources/files/google_sans_ofl.txt` bundles the complete license from the [official Google Fonts distribution repository](https://github.com/google/fonts/blob/main/ofl/googlesans/OFL.txt). The SIL Open Font License permits bundling and embedding with software, with the license preserved. The notice is a packaged resource so binary distributions retain it as well.

The bundled font's embedded copyright notice is “Copyright 2025 The Google Sans Project Authors (github.com/googlefonts/googlesans)”; its embedded license URL is `https://openfontlicense.org`, and its OpenType weight is 500.

Surrounding typography and controls retain Tallybook's design tokens. The Google button uses the approved neutral variant (#F2F2F2 fill, #1F1F1F text, no stroke in Google's guideline) in both app themes. Only the soft drop shadow is our addition, which the guideline does not mention. It has localized “Continue with Google” copy, 14/20 Google Sans Medium, 12 dp outer horizontal padding, and a 10 dp gap between logo and text. Its minimum touch height follows the app's 48 dp accessibility target, and it expands for enlarged text.
