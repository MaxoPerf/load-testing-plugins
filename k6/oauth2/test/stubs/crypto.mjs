import { createHash, randomBytes } from 'node:crypto';

export default {
  randomBytes: (size) => Uint8Array.from(randomBytes(size)).buffer,
  sha256: (input, encoding) =>
    createHash('sha256').update(input).digest(encoding === 'hex' ? 'hex' : 'base64url'),
};
