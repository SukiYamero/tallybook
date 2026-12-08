# Google sign-in assets

The Google CTA follows the [Google Identity branding guidelines](https://developers.google.com/identity/branding-guidelines), reviewed on 2026-10-07 (page updated 2026-07-07).

- `composeResources/drawable/google_sign_in_g.png` is the unmodified current gradient logo downloaded from the [official Google branding asset](https://developers.google.com/static/identity/images/g-logo.png). It is displayed with preserved aspect ratio and no tint.
- `composeResources/font/google_sans_medium.ttf` is the unmodified Google Sans Medium font served by the [Google Fonts CSS endpoint](https://fonts.googleapis.com/css2?family=Google+Sans:wght@500&display=swap), through `fonts.gstatic.com`. It is used only for the Google CTA.
- `composeResources/files/google_sans_ofl.txt` bundles the complete license from the [official Google Fonts distribution repository](https://github.com/google/fonts/blob/main/ofl/googlesans/OFL.txt). The SIL Open Font License permits bundling and embedding with software, with the license preserved. The notice is a packaged resource so binary distributions retain it as well.

The bundled font's embedded copyright notice is “Copyright 2025 The Google Sans Project Authors (github.com/googlefonts/googlesans)”; its embedded license URL is `https://openfontlicense.org`, and its OpenType weight is 500.

Surrounding typography and controls retain Tallybook's design tokens. The Google button uses the approved light variant in both app themes, localized “Continue with Google” copy, 14/20 Google Sans Medium, 12 dp outer horizontal padding, and a 10 dp gap between logo and text. Its minimum touch height follows the app's 48 dp accessibility target, and it expands for enlarged text.
