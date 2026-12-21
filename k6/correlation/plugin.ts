/** A standalone k6 module. Create a fresh binding set in each iteration. */
export function k6CorrelationPlugin():string {
  return String.raw`import http from 'k6/http';
import exec from 'k6/execution';
import encoding from 'k6/encoding';
import { check, fail } from 'k6';

function reject() {
  check(false, { 'MiniPerf correlation': ok => ok });
  fail('MiniPerf correlation failed');
}

function fits(text, limit) {
  return typeof text === 'string' && text.length > 0 && text.length <= limit &&
    (text.length * 3 <= limit || Math.floor(encoding.b64encode(text, 'rawstd').length * 3 / 4) <= limit);
}

function origin(url) {
  const match = /^(https?):\/\/([^/?#@\s\\]+)(?:[/?]|$)/i.exec(url);
  if (!match) throw Error();
  const scheme = match[1].toLowerCase();
  return scheme + '://' + match[2].toLowerCase().replace(scheme === 'https' ? /:443$/ : /:80$/, '');
}

// k6's JSON decoder keeps the last duplicate key and replaces lone surrogate
// escapes. Inspect the original tokens before trusting any decoded value.
function parse(text) {
  const data = JSON.parse(text);
  const objects = [];
  const tokens = /"(?:[^"\\]|\\.)*"\s*:?|[{}]/g;
  let match;
  while ((match = tokens.exec(text))) {
    const jsonToken = match[0];
    if (jsonToken === '{') objects.push(new Set());
    else if (jsonToken === '}') objects.pop();
    else {
      const rest = jsonToken.replace(/\\\\|\\ud[89ab]..\\ud[c-f]../gi, '');
      if (/\\ud[89a-f]/i.test(rest)) throw Error();
      if (jsonToken.endsWith(':')) {
        const name = JSON.parse(jsonToken.slice(0, -1));
        const keys = objects[objects.length - 1];
        if (keys.has(name)) throw Error();
        keys.add(name);
      }
    }
  }
  return data;
}

function readHeader(headers, name) {
  // k6 joins repeated response fields with a comma. Reject joined values too.
  const matches = Object.keys(headers).filter(key => key.toLowerCase() === name);
  if (matches.length !== 1) throw Error();
  const value = headers[matches[0]];
  if (typeof value !== 'string' || value.includes(',')) throw Error();
  if (name === 'content-type') return value.split(';', 1)[0].replace(/^[ \t]+|[ \t]+$/g, '').toLowerCase();
  if (value.length > 4096 || !/^[\x21-\x7e]+$/.test(value)) throw Error();
  return value;
}

const fieldName = /^[A-Za-z_][A-Za-z0-9_]{0,63}$/;

function readPairs(input, text) {
  const pairs = text ? input.split(/\r?\n/) : input.split('&');
  if (text && pairs[pairs.length - 1] === '') pairs.pop();
  if (!pairs.length || pairs.length > 128) throw Error();
  const seen = new Set();
  const fields = new Map();
  for (const pair of pairs) {
    const index = pair.indexOf('=');
    const name = pair.slice(0, index);
    if (index < 1 || !fieldName.test(name) || seen.has(name.toLowerCase())) throw Error();
    seen.add(name.toLowerCase());
    const raw = pair.slice(index + 1);
    const value = text ? raw : decodeURIComponent(raw.replace(/\+/g, ' '));
    if (value.length > 4096 || !/^[\x20-\x7e]+$/.test(value)) throw Error();
    fields.set(name, value);
  }
  return fields;
}

function readFields(response, kind, source) {
  if (kind === 'location') {
    const location = readHeader(response.headers, 'location');
    const split = location.indexOf('?');
    if (split < 0 || location.startsWith('//') || /[#\\]/.test(location)) throw Error();
    // Relative references cannot contain a colon in the first path segment.
    // Never send a request to the supplied Location.
    if (/^[^/?]*:/.test(location) && origin(location) !== source) throw Error();
    return readPairs(location.slice(split + 1), false);
  }
  const text = kind === 'text';
  if (!text && kind !== 'form') throw Error();
  const expected = text ? 'text/plain' : 'application/x-www-form-urlencoded';
  if (readHeader(response.headers, 'content-type') !== expected) throw Error();
  const body = response.body;
  if (typeof body !== 'string' || !body.length || body.length > 32768 ||
      (!text && /[^\x21-\x7e]/.test(body))) throw Error();
  return readPairs(body, text);
}

// Cookies, XML and HTML inputs. Every reader accepts exactly one match and
// rejects anything it cannot prove (DOCTYPE, CDATA, prefixes, duplicates).
const xmlName = /^[A-Za-z_][A-Za-z0-9_-]{0,63}$/;
const xmlPath = /^(?:\/[A-Za-z_][A-Za-z0-9_-]{0,63}){1,8}(?:\/@[A-Za-z_][A-Za-z0-9_-]{0,63})?$/;
const entities = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" };

function decodeEntities(raw) {
  if (/&(?![a-z]+;)/.test(raw)) throw Error();
  return raw.replace(/&([a-z]+);/g, (_, name) => {
    if (!Object.prototype.hasOwnProperty.call(entities, name)) throw Error();
    return entities[name];
  });
}

function publicValue(value) {
  if (typeof value !== 'string' || !value.length || value.length > 4096 || !/^[\x20-\x7e]+$/.test(value)) throw Error();
  return value;
}

function mediaOf(response, allowed) {
  if (!allowed.includes(readHeader(response.headers, 'content-type'))) throw Error();
  const body = response.body;
  if (typeof body !== 'string' || !body.length || body.length > 32768) throw Error();
  return body;
}

function readCookie(response, name) {
  const found = response.cookies && response.cookies[name];
  if (!Array.isArray(found) || found.length !== 1) throw Error();
  const value = found[0].value;
  if (typeof value !== 'string' || !value.length || value.length > 4096 || !/^[\x21-\x7e]+$/.test(value) || /[;,]/.test(value)) throw Error();
  return value;
}

function parseXml(text) {
  const root = { kids: [], text: '' };
  const stack = [root];
  const pieces = /<!--[\s\S]*?-->|<(\/?)([^\s\/>]+)((?:\s+[^\s=\/>]+\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(\/?)>|[^<>]+/g;
  let rest = text.replace(/^<\?xml\s[^>]*\?>/, '');
  let at = 0;
  while (at < rest.length) {
    pieces.lastIndex = at;
    const match = pieces.exec(rest);
    if (!match) throw Error();
    at = pieces.lastIndex;
    const piece = match[0];
    const top = stack[stack.length - 1];
    if (piece.startsWith('<!--')) continue;
    if (piece[0] !== '<') {
      if (/\S/.test(piece)) {
        if (top === root) throw Error();
        top.text += decodeEntities(piece);
      }
      continue;
    }
    if (!xmlName.test(match[2])) throw Error();
    if (match[1]) {
      if (match[2] !== top.name || match[3] || match[4]) throw Error();
      stack.pop();
      continue;
    }
    const node = { name: match[2], attrs: new Map(), kids: [], text: '' };
    const attrs = /([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
    let attr;
    while ((attr = attrs.exec(match[3]))) {
      if (!xmlName.test(attr[1]) || node.attrs.has(attr[1])) throw Error();
      node.attrs.set(attr[1], decodeEntities(attr[2] === undefined ? attr[3] : attr[2]));
    }
    top.kids.push(node);
    if (!match[4]) stack.push(node);
  }
  if (stack.length !== 1 || root.kids.length !== 1) throw Error();
  return root;
}

function readXml(response, path, cache) {
  if (!xmlPath.test(path)) throw Error();
  if (!cache.has('xml')) cache.set('xml', parseXml(mediaOf(response, ['application/xml', 'text/xml'])));
  const steps = path.slice(1).split('/');
  const attribute = steps[steps.length - 1][0] === '@' ? steps.pop().slice(1) : null;
  let node = cache.get('xml');
  for (const step of steps) {
    const next = node.kids.filter(kid => kid.name === step);
    if (next.length !== 1) throw Error();
    node = next[0];
  }
  if (attribute !== null) {
    if (!node.attrs.has(attribute)) throw Error();
    return publicValue(node.attrs.get(attribute));
  }
  if (node.kids.length) throw Error();
  return publicValue(node.text);
}

// Linear scans only: a hostile body must never trigger regex backtracking.
function stripComments(body) {
  let out = '';
  let at = 0;
  for (;;) {
    const open = body.indexOf('<!--', at);
    if (open < 0) return out + body.slice(at);
    const close = body.indexOf('-->', open + 4);
    if (close < 0) throw Error();
    out += body.slice(at, open);
    at = close + 3;
  }
}

function inputTags(html) {
  const lower = html.toLowerCase();
  const tags = [];
  let at = 0;
  while ((at = lower.indexOf('<input', at)) >= 0) {
    let i = at + 6;
    if (i < html.length && /[A-Za-z0-9_:.-]/.test(html[i])) { at = i; continue; }
    let end = -1;
    for (; i < html.length; i++) {
      const c = html[i];
      if (c === '>') { end = i; break; }
      if (c === '"' || c === "'") {
        i = html.indexOf(c, i + 1);
        if (i < 0) throw Error();
      }
    }
    if (end < 0 || end - at > 4096) throw Error();
    tags.push(html.slice(at + 6, end));
    at = end;
  }
  return tags;
}

function inputAttributes(text) {
  const attrs = new Map();
  const nameStart = /[A-Za-z_:]/;
  const nameChar = /[A-Za-z0-9_:.-]/;
  const space = /\s/;
  let at = 0;
  const skip = () => { while (at < text.length && space.test(text[at])) at++; };
  while (at < text.length) {
    skip();
    const start = at;
    if (!nameStart.test(text[at] || ' ')) {
      // Not an attribute name: skip the rest of this word.
      while (at < text.length && !space.test(text[at])) at++;
      if (at === start) at++;
      continue;
    }
    while (at < text.length && nameChar.test(text[at])) at++;
    const key = text.slice(start, at).toLowerCase();
    skip();
    if (text[at] !== '=') continue;
    at++;
    skip();
    const quote = text[at];
    if (quote !== '"' && quote !== "'") continue;
    const close = text.indexOf(quote, at + 1);
    if (close < 0) continue;
    if (attrs.has(key)) throw Error();
    attrs.set(key, text.slice(at + 1, close));
    at = close + 1;
  }
  return attrs;
}

function readHtml(response, name, cache) {
  if (!cache.has('html')) cache.set('html', inputTags(stripComments(mediaOf(response, ['text/html']))));
  const matches = cache.get('html').map(inputAttributes).filter(attrs => attrs.get('name') === name);
  if (matches.length !== 1 || !matches[0].has('value')) throw Error();
  return publicValue(decodeEntities(matches[0].get('value')));
}

function readSelector(response, rule, source, cache) {
  if (!rule || typeof rule !== 'object' || Object.keys(rule).length !== 1) throw Error();
  const kind = Object.keys(rule)[0];
  const key = rule[kind];
  if (typeof key !== 'string') throw Error();
  if (kind === 'header') {
    if (!/^x-(?:[a-z][a-z0-9]{0,30}-){1,3}id$/.test(key)) throw Error();
    return readHeader(response.headers, key);
  }
  if (kind === 'xml') return readXml(response, key, cache);
  if (!fieldName.test(key)) throw Error();
  if (kind === 'setCookie') return readCookie(response, key);
  if (kind === 'html') return readHtml(response, key, cache);
  if (!cache.has(kind)) cache.set(kind, readFields(response, kind, source));
  const fields = cache.get(kind);
  if (!fields.has(key)) throw Error();
  return fields.get(key);
}

export function createCorrelation(initial) {
  const settings = exec.test.options;
  if (settings.httpDebug || settings.hosts) exec.test.abort('Unsafe k6 correlation settings');
  const values = new Map(initial);

  // ttl maps a rule name to milliseconds. An expired value is never sent.
  function deadlines(rules, ttl) {
    if (ttl === undefined) return {};
    if (!ttl || typeof ttl !== 'object' || Array.isArray(ttl)) throw Error();
    for (const [name, ms] of Object.entries(ttl)) {
      if (!Object.prototype.hasOwnProperty.call(rules, name) || !Number.isInteger(ms) || ms < 1 || ms > 3600000) throw Error();
    }
    return ttl;
  }

  function extract(response, rules, ttl) {
    try {
      const limits = deadlines(rules, ttl);
      const now = Date.now();
      const source = origin(response.url);
      let data;
      if (Object.values(rules).some(Array.isArray)) {
        if (!fits(response.body, 32768)) throw Error();
        data = parse(response.body);
      }
      const pending = new Map();
      const cache = new Map();
      for (const [name, path] of Object.entries(rules)) {
        if (!Array.isArray(path)) {
          pending.set(name, { source, encoded: encodeURIComponent(readSelector(response, path, source, cache)), until: limits[name] ? now + limits[name] : 0 });
          continue;
        }
        if (!path.length || path.length > 16) throw Error();
        let value = data;
        for (const key of path) {
          // Avoid JavaScript's implicit coercion between 0 and "0".
          if (Array.isArray(value)) {
            if (!Number.isInteger(key) || key < 0 || key > 65535) throw Error();
          } else if (!value || typeof value !== 'object' || typeof key !== 'string') throw Error();
          if (!Object.prototype.hasOwnProperty.call(value, key)) throw Error();
          value = value[key];
        }
        if (!fits(value, 4096)) throw Error();
        pending.set(name, { source, encoded: encodeURIComponent(value), until: limits[name] ? now + limits[name] : 0 });
      }
      if (!pending.size) throw Error();
      // A repeated producer, such as a loop body, replaces its previous capture atomically.
      pending.forEach((value, name) => values.set(name, value));
    } catch {
      values.clear();
      reject();
    }
  }

  function request(method, url, query, params, body = null) {
    try {
      if (!params.tags.name || typeof url !== 'string' || url.includes('#')) throw Error();
      if (query) {
        const target = origin(url);
        const pairs = Object.entries(query).map(([key, name]) => {
          const value = values.get(name);
          if (!value || target !== value.source || (value.until && Date.now() > value.until)) throw Error();
          return encodeURIComponent(key) + '=' + value.encoded;
        });
        if (!pairs.length) throw Error();
        url += (url.includes('?') ? '&' : '?') + pairs.join('&');
      }
      // Suppress native warnings that include the URL on transport errors.
      return http.request(method, url, body, { ...params, redirects: 0, throw: true });
    } catch { reject(); }
  }

  // A value that runtime AI read from a response of the given origin.
  function bind(name, value, url) {
    try {
      if (!fits(value, 4096)) throw Error();
      values.set(name, { source: origin(url), encoded: encodeURIComponent(value) });
    } catch {
      values.clear();
      reject();
    }
  }

  // True when the extracted value equals the literal. An unbound name never matches.
  function is(name, expected) {
    const value = values.get(name);
    return !!value && !(value.until && Date.now() > value.until) && value.encoded === encodeURIComponent(expected);
  }

  return { extract, request, bind, is, fork: () => createCorrelation(values) };
}
`;
}
