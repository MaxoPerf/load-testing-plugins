// Tests set server.handler(url, body, params) and read server.calls.
export const server = { handler: null, calls: [] };

function post(url, body, params) {
  const call = { url, body: { ...body }, params };
  server.calls.push(call);
  return server.handler(url, call.body, params);
}

export default { post, expectedStatuses: (...statuses) => ({ statuses }) };
