# sv

Everything you need to build a Svelte project, powered by [`sv`](https://github.com/sveltejs/cli).

## Creating a project

If you're seeing this, you've probably already done this step. Congrats!

```sh
# create a new project in the current directory
npx sv create

# create a new project in my-app
npx sv create my-app
```

## Developing

Once you've created a project and installed dependencies with `npm install` (or `pnpm install` or `yarn`), start a development server:

```sh
npm run dev

# or start the server and open the app in a new browser tab
npm run dev -- --open
```

## Building

To create a production version of your app:

```sh
npm run build
```

You can preview the production build with `npm run preview`.

> To deploy your app, you may need to install an [adapter](https://svelte.dev/docs/kit/adapters) for your target environment.

## Internationalization

UI strings live in `messages/*.json` and compile into `src/lib/paraglide` with `@inlang/paraglide-js`. Locale selection runs on the client (`localStorage` key `traceway_locale`, then `navigator.languages`, then `en`) without URL prefixes.

### Files

- `messages/en.json`: base English strings
- `messages/zh-CN.json`: Simplified Chinese strings
- `project.inlang/settings.json`: locale list and message path pattern
- `project.inlang/paraglide.config.ts`: compiler output dir and locale strategy
- `src/lib/state/locale.svelte.ts`: locale state (`SUPPORTED_LOCALES`, `changeLocale`, `initLocale`)
- `src/lib/state/locale-preference.svelte.ts`: the account's language, saved on the server (`''` follows the browser)
- `src/lib/components/language-switcher.svelte`: language menu of `/login` and `/register`; signed-in users choose on the Preferences tab of `/account`

### Add or edit a string

1. Add the key to `messages/en.json` and every other file in `messages/`. Use lowercase `snake_case` keys and `{param}` placeholders, with the same placeholder names in every locale.
2. Compile the generated functions:
   ```sh
   npm run i18n:compile
   ```
   `npm run dev`, `npm run check`, `npm run test`, and `npm run build` run this step automatically.
3. Call the generated function from `$lib/paraglide/messages`:

   ```ts
   import * as m from '$lib/paraglide/messages';

   const label = m.shell_logout();
   const summary = m.issues_tab_logs({ count: String(total) });
   ```

### Add a locale

1. Add the locale code (for example `"ja"`) to `locales` in `project.inlang/settings.json`.
2. Copy `messages/en.json` to `messages/<locale>.json` and translate the values. Keep `{param}` placeholder names unchanged.
3. Add an entry to `SUPPORTED_LOCALES` in `src/lib/state/locale.svelte.ts`, and the code to `supportedLocales` in `backend/app/controllers/user_preference.controller.go`.
4. Run `npm run i18n:compile && npm run check && npm run test`.
