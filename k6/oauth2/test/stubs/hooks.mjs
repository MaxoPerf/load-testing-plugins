const stubs = {
  k6: './k6.mjs',
  'k6/http': './http.mjs',
  'k6/crypto': './crypto.mjs',
  'k6/encoding': './encoding.mjs',
};

export function resolve(specifier, context, next) {
  if (stubs[specifier]) return { url: new URL(stubs[specifier], import.meta.url).href, shortCircuit: true };
  return next(specifier, context);
}
