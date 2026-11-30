// JavaScriptSandbox exposes JavaScript globals without the browser's timing or UTF-8 helpers.
const startTime = Date.now();
globalThis.performance ??= { timeOrigin: startTime, now: () => Date.now() - startTime };
globalThis.process ??= Object.freeze({});

// Android enforces wall time by closing the sandbox. The interpreter's immediate yields
// still run as microtasks. Timed shell commands are absent from the allowlist.
globalThis.setTimeout ??= (callback, delay = 0, ...args) => {
  const ticket = { cancelled: false };
  if (delay <= 0) Promise.resolve().then(() => { if (!ticket.cancelled) callback(...args); });
  return ticket;
};
globalThis.clearTimeout ??= (ticket) => { if (ticket) ticket.cancelled = true; };
globalThis.setInterval ??= () => ({ cancelled: false });
globalThis.clearInterval ??= globalThis.clearTimeout;
globalThis.TextEncoder ??= class {
  encode(value = "") {
    const escaped = encodeURIComponent(String(value).toWellFormed());
    const bytes = [];
    for (let i = 0; i < escaped.length; i++) {
      if (escaped[i] === "%") {
        bytes.push(Number.parseInt(escaped.slice(i + 1, i + 3), 16));
        i += 2;
      } else {
        bytes.push(escaped.charCodeAt(i));
      }
    }
    return Uint8Array.from(bytes);
  }
};

globalThis.TextDecoder ??= class {
  decode(buffer = new Uint8Array()) {
    const bytes = ArrayBuffer.isView(buffer)
      ? new Uint8Array(buffer.buffer, buffer.byteOffset, buffer.byteLength)
      : new Uint8Array(buffer);
    let result = "";
    for (let i = 0; i < bytes.length;) {
      const first = bytes[i++];
      if (first < 0x80) {
        result += String.fromCharCode(first);
        continue;
      }
      const rest = first >= 0xc2 && first <= 0xdf ? 1
        : first >= 0xe0 && first <= 0xef ? 2
        : first >= 0xf0 && first <= 0xf4 ? 3 : 0;
      if (rest === 0) {
        result += "\ufffd";
        continue;
      }
      let point = first & (0x7f >> (rest + 1));
      let consumed = 0;
      for (; consumed < rest && i < bytes.length; consumed++) {
        const next = bytes[i];
        if (next < 0x80 || next > 0xbf || (consumed === 0 && (
          (first === 0xe0 && next < 0xa0) || (first === 0xed && next > 0x9f) ||
          (first === 0xf0 && next < 0x90) || (first === 0xf4 && next > 0x8f)
        ))) break;
        point = (point << 6) | (next & 0x3f);
        i++;
      }
      result += consumed === rest ? String.fromCodePoint(point) : "\ufffd";
    }
    return result.charCodeAt(0) === 0xfeff ? result.slice(1) : result;
  }
};
