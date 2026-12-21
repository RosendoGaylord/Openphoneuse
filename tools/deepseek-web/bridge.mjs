// The SDK runs in an isolated, bundled WebView. HTTP is provided only by
// the native bridge, which restricts destinations to DeepSeek.
import DeepSeek from 'ds2api';

const CHUNK = 16 * 1024;
function encode(bytes) {
  return btoa(String.fromCharCode(...bytes));
}
function decode(text) {
  return Uint8Array.from(atob(text), c => c.charCodeAt(0));
}

export function nativeFetch(native) {
  return async (url, init = {}) => {
    const signal = init.signal;
    signal?.throwIfAborted();
    const headers = new Headers(init.headers);
    let upload = '';
    try {
      if (init.body != null) {
        const encoded = new Response(init.body);
        if (!headers.has('content-type') && encoded.headers.has('content-type')) {
          headers.set('content-type', encoded.headers.get('content-type'));
        }
        const bytes = new Uint8Array(await encoded.arrayBuffer());
        upload = native.beginUpload();
        for (let i = 0; i < bytes.length; i += CHUNK) {
          native.appendUpload(upload, encode(bytes.subarray(i, i + CHUNK)));
        }
      }
      const packet = JSON.parse(native.open(String(url), init.method || 'GET',
        JSON.stringify(Object.fromEntries(headers)), upload));
      if (packet.error) throw Error(packet.error);
      let closed = false;
      const close = () => {
        if (closed) return;
        closed = true;
        signal?.removeEventListener('abort', close);
        native.closeFetch(packet.id);
      };
      signal?.addEventListener('abort', close, {once: true});
      if ([204, 205, 304].includes(packet.status)) {
        close();
        return new Response(null, {status: packet.status, headers: packet.headers});
      }
      const stream = new ReadableStream({
        pull(controller) {
          try {
            signal?.throwIfAborted();
            const result = JSON.parse(native.read(packet.id));
            if (result.error) throw Error(result.error);
            if (result.done) { close(); controller.close(); }
            else controller.enqueue(decode(result.data));
          } catch (error) {
            close();
            controller.error(error);
          }
        },
        cancel: close
      });
      return new Response(stream, {status: packet.status, headers: packet.headers});
    } finally {
      if (upload) native.dropUpload(upload);
    }
  };
}

export async function runBridge(native) {
  try {
    const info = JSON.parse(native.info());
    let body = '';
    for (let offset = 0; offset < info.bodyLength;) {
      const chunk = native.requestChunk(offset);
      if (!chunk) throw Error('Incomplete request body');
      body += chunk;
      offset += chunk.length;
    }
    const client = new DeepSeek({
      apiKey: '',
      accounts: [{token: info.token}],
      tokenCacheFile: false,
      fetch: nativeFetch(native),
      maxRetries: 2
    });
    const result = await client.fetch(new Request('https://deepseek-web.luimas.invalid' + info.path, {
      method: info.method,
      ...(info.method === 'POST' ? {headers: {'content-type':'application/json'}, body} : {})
    }));
    native.resultStart(result.status, result.headers.get('content-type') || 'application/json');
    if (result.body) {
      const reader = result.body.getReader();
      try {
        for (;;) {
          const item = await reader.read();
          if (item.done) break;
          for (let i = 0; i < item.value.length; i += CHUNK) {
            native.resultChunk(encode(item.value.subarray(i, i + CHUNK)));
          }
        }
      } finally { reader.releaseLock(); }
    }
    native.resultEnd();
  } catch {
    native.resultFail();
  }
}

if (globalThis.LuimasDeepSeekNative) {
  void runBridge(globalThis.LuimasDeepSeekNative);
}
