// Maps the k6 built-in modules to Node stubs so index.js runs under node --test.
import { register } from 'node:module';

register('./stubs/hooks.mjs', import.meta.url);
