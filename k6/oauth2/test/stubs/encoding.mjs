export default {
  b64encode: (input, encoding) =>
    Buffer.from(input).toString(encoding === 'std' ? 'base64' : 'base64url'),
};
