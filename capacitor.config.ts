import type { CapacitorConfig } from '@capacitor/cli';
import pkg from './package.json';

// The shell has no UI of its own: it opens the live TuComida POS web app.
// Every portal change reaches the app without a new APK.
const PORTAL = 'https://tucomida-pos.web.app';

const config: CapacitorConfig = {
  appId: 'food.tucomida.pos',
  appName: 'TuComida POS',
  webDir: 'www',
  server: {
    url: PORTAL,
    cleartext: false,
    // Only TuComida POS & Firebase Auth hosts open inside the app.
    // Every other host is handed to the system (browser, WhatsApp, dialer...).
    allowNavigation: ['tucomida-pos.web.app', 'tucomida-pos.firebaseapp.com'],
  },
  android: {
    // The portal can read this to recognise the app: TuComidaApp/<version>.
    // The version comes from package.json, which Gradle also uses for versionName.
    appendUserAgent: `TuComidaApp/${pkg.version}`,
    allowMixedContent: false,
    webContentsDebuggingEnabled: false,
  },
  backgroundColor: '#28661A',
};

export default config;
