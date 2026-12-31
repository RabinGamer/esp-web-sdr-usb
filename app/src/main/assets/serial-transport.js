// WebSocket serial transport for the Android USB bridge.
//
// This replaces the WebSerial/WebUSB implementation of serial-transport.js in
// esp-web-sdr. The native Android app owns the USB-UART adapter (CP2102, CH340
// or FTDI) and exposes it on ws://127.0.0.1:8765. WebSocketPort implements the
// same serial-port contract that radio.js expects from navigator.serial:
//
//   binary WebSocket frames WebView -> native : raw bytes to write to the UART
//   binary WebSocket frames native -> WebView : raw bytes read from the UART
//   text WebSocket frames (JSON)              : open / setSignals / close
(function (root) {
  'use strict';

  const WS_URL = 'ws://127.0.0.1:8765';
  const INFO_KEY = 'espSdrWsUsbInfo';
  const FALLBACK_INFO = Object.freeze({ usbVendorId: 0x10c4, usbProductId: 0xea60 });
  const OPEN_TIMEOUT_MS = 70000;
  const CONTROL_TIMEOUT_MS = 4000;
  const CLOSE_TIMEOUT_MS = 1500;

  function loadInfo() {
    try {
      const info = JSON.parse(localStorage.getItem(INFO_KEY) || 'null');
      if (
        info &&
        Number.isInteger(info.usbVendorId) &&
        Number.isInteger(info.usbProductId) &&
        info.usbVendorId > 0
      )
        return { usbVendorId: info.usbVendorId, usbProductId: info.usbProductId };
    } catch (e) {}
    return null;
  }

  function saveInfo(info) {
    try {
      localStorage.setItem(INFO_KEY, JSON.stringify(info));
    } catch (e) {}
  }

  function asUint8Array(chunk) {
    if (chunk instanceof Uint8Array) return chunk;
    if (chunk instanceof ArrayBuffer) return new Uint8Array(chunk);
    if (ArrayBuffer.isView(chunk))
      return new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength);
    return null;
  }

  function failSession(port, session, error) {
    if (!session.active) return;
    session.active = false;
    if (port.session === session) {
      port.session = null;
      port.readable = null;
      port.writable = null;
    }
    for (const pending of session.pending.values()) {
      clearTimeout(pending.timer);
      pending.reject(error);
    }
    session.pending.clear();
    try {
      session.streamController?.error(error);
    } catch (e) {}
    try {
      session.ws?.close(1011, 'USB serial error');
    } catch (e) {}
  }

  class WebSocketPort {
    constructor() {
      this.kind = 'websocket';
      this.readable = null;
      this.writable = null;
      this.session = null;
      this.setup = null;
      this.closing = null;
      this.info = loadInfo();
      this.signals = { dataTerminalReady: false, requestToSend: false, break: false };
      this.nextControlId = 1;
    }

    getInfo() {
      const info = this.info || loadInfo() || FALLBACK_INFO;
      return { usbVendorId: info.usbVendorId, usbProductId: info.usbProductId };
    }

    async open({
      baudRate = 2000000,
      dataBits = 8,
      stopBits = 1,
      parity = 'none',
      flowControl = 'none',
    } = {}) {
      if (this.session || this.setup) throw Error('The USB serial port is already open.');
      if (this.closing) await this.closing;
      if (this.session || this.setup) throw Error('The USB serial port is already open.');
      if (
        dataBits !== 8 ||
        stopBits !== 1 ||
        parity !== 'none' ||
        (flowControl !== undefined && flowControl !== null && flowControl !== 'none')
      )
        throw Error('Only 8N1 serial without flow control is supported.');
      if (!Number.isInteger(baudRate) || baudRate <= 0) throw Error('Invalid baud rate.');

      const session = {
        active: true,
        opened: false,
        ws: null,
        streamController: null,
        pending: new Map(),
        closeWaiters: [],
      };
      this.setup = session;

      const readable = new ReadableStream({
        start: (controller) => {
          session.streamController = controller;
        },
        cancel: () => this.close().catch(() => {}),
      });
      const writable = new WritableStream({
        write: (chunk) => {
          if (!session.active || !session.opened)
            return Promise.reject(Error('The serial port is closed.'));
          const ws = session.ws;
          if (!ws || ws.readyState !== WebSocket.OPEN)
            return Promise.reject(Error('The USB serial bridge is not connected.'));
          const bytes = asUint8Array(chunk);
          if (!bytes || !bytes.byteLength) return Promise.resolve();
          try {
            ws.send(bytes);
          } catch (e) {
            return Promise.reject(Error('Serial write failed: ' + (e?.message || e)));
          }
          return Promise.resolve();
        },
        close: () => {},
        abort: () => {
          this.close().catch(() => {});
        },
      });

      const ackPromise = new Promise((resolve, reject) => {
        session.openResolve = resolve;
        session.openReject = reject;
      });

      let timer = null;
      const finishHandshake = (error, ack) => {
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        if (error) {
          if (!session.openReject) return;
          const reject = session.openReject;
          session.openReject = null;
          session.openResolve = null;
          session.active = false;
          try {
            session.ws?.close();
          } catch (e) {}
          reject(error);
        } else if (session.openResolve) {
          const resolve = session.openResolve;
          session.openResolve = null;
          session.openReject = null;
          session.opened = true;
          resolve(ack);
        }
      };

      let ws;
      try {
        ws = new WebSocket(WS_URL);
      } catch (e) {
        this.setup = null;
        throw Error('Could not connect to the local USB bridge: ' + (e?.message || e));
      }
      session.ws = ws;
      ws.binaryType = 'arraybuffer';
      timer = setTimeout(() => {
        finishHandshake(
          Error(
            'Timed out waiting for the USB serial port to open. If a USB permission dialog is shown, allow it and try again.',
          ),
        );
      }, OPEN_TIMEOUT_MS);

      ws.onopen = () => {
        if (!session.active) return;
        try {
          ws.send(
            JSON.stringify({
              type: 'open',
              baudRate,
              dataBits,
              stopBits,
              parity,
              flowControl: flowControl || 'none',
            }),
          );
        } catch (e) {
          finishHandshake(Error('Could not send the open request to the USB bridge.'));
        }
      };

      ws.onmessage = (event) => {
        if (event.data instanceof ArrayBuffer) {
          if (!session.active || !session.opened) return;
          try {
            session.streamController?.enqueue(new Uint8Array(event.data));
          } catch (e) {}
          return;
        }
        if (typeof event.data !== 'string') return;
        let message;
        try {
          message = JSON.parse(event.data);
        } catch (e) {
          return;
        }
        if (!message || typeof message !== 'object') return;
        if (!session.opened) {
          if (message.type === 'open') {
            if (message.ok) finishHandshake(null, message);
            else finishHandshake(Error(message.error || 'Could not open the USB serial port.'));
          } else if (message.type === 'error') {
            finishHandshake(Error(message.message || 'The USB bridge reported an error.'));
          }
          return;
        }
        if (message.type === 'setSignals') {
          const pending = session.pending.get(message.id);
          if (!pending) return;
          session.pending.delete(message.id);
          clearTimeout(pending.timer);
          if (message.ok) pending.resolve();
          else pending.reject(Error(message.error || 'Could not update the serial control lines.'));
        } else if (message.type === 'error') {
          failSession(this, session, Error(message.message || 'The USB serial device was disconnected.'));
        }
      };

      ws.onerror = () => {
        if (!session.opened) {
          finishHandshake(
            Error('Could not connect to the local USB bridge at ' + WS_URL + '.'),
          );
        }
      };

      ws.onclose = () => {
        if (!session.opened) {
          finishHandshake(
            Error('The local USB bridge closed the connection before the serial port opened.'),
          );
        } else if (session.active) {
          failSession(
            this,
            session,
            Error('USB serial connection closed. Reconnect the adapter and try again.'),
          );
        }
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        const waiters = session.closeWaiters.splice(0);
        for (const done of waiters) done();
      };

      let ack;
      try {
        ack = await ackPromise;
      } catch (e) {
        this.setup = null;
        throw e;
      }

      const info = ack.info || {};
      if (
        Number.isInteger(info.usbVendorId) &&
        Number.isInteger(info.usbProductId) &&
        info.usbVendorId > 0
      ) {
        this.info = { usbVendorId: info.usbVendorId, usbProductId: info.usbProductId };
        saveInfo(this.info);
      }
      this.setup = null;
      this.session = session;
      this.readable = readable;
      this.writable = writable;
      this.signals = { dataTerminalReady: false, requestToSend: false, break: false };
    }

    request(session, payload, timeoutMs = CONTROL_TIMEOUT_MS) {
      return new Promise((resolve, reject) => {
        if (!session || !session.active || !session.opened) {
          reject(Error('The USB serial port is not open.'));
          return;
        }
        const id = this.nextControlId++;
        const timer = setTimeout(() => {
          if (session.pending.delete(id)) reject(Error('Timed out waiting for the USB bridge.'));
        }, timeoutMs);
        session.pending.set(id, { resolve, reject, timer });
        try {
          session.ws.send(JSON.stringify({ ...payload, id }));
        } catch (e) {
          clearTimeout(timer);
          session.pending.delete(id);
          reject(Error('Could not send a control request to the USB bridge.'));
        }
      });
    }

    async setSignals(signals = {}) {
      const session = this.session;
      if (!session || !session.active) throw Error('The USB serial port is not open.');
      const previous = this.signals;
      const next = { ...this.signals, ...signals };
      const payload = { type: 'setSignals' };
      if (signals.dataTerminalReady !== undefined)
        payload.dataTerminalReady = !!next.dataTerminalReady;
      if (signals.requestToSend !== undefined) payload.requestToSend = !!next.requestToSend;
      if (signals.break !== undefined) payload.break = !!next.break;
      this.signals = next;
      if (Object.keys(payload).length === 1) return;
      try {
        await this.request(session, payload);
      } catch (e) {
        if (this.session === session) this.signals = previous;
        throw e;
      }
    }

    async close() {
      if (this.closing) return this.closing;
      const session = this.session;
      if (!session) return;
      this.session = null;
      this.readable = null;
      this.writable = null;
      session.active = false;
      const closePromise = new Promise((resolve) => {
        let done = false;
        const finish = () => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          resolve();
        };
        const timer = setTimeout(finish, CLOSE_TIMEOUT_MS);
        session.closeWaiters.push(finish);
        for (const pending of session.pending.values()) {
          clearTimeout(pending.timer);
          pending.reject(Error('The serial port was closed.'));
        }
        session.pending.clear();
        try {
          session.streamController?.close();
        } catch (e) {}
        const ws = session.ws;
        if (!ws || ws.readyState === WebSocket.CLOSED) {
          finish();
          return;
        }
        try {
          ws.close(1000, 'Closing serial port');
        } catch (e) {
          finish();
        }
      });
      this.closing = closePromise;
      closePromise.then(() => {
        if (this.closing === closePromise) this.closing = null;
      });
      return closePromise;
    }
  }

  // The app talks to a single native USB bridge, so there is one logical port.
  // It is reused across connects, baud-rate switches and automatic reconnects.
  const sharedPort = new WebSocketPort();

  root.SerialConnection = {
    WebSocketPort,
    supported: () =>
      typeof WebSocket !== 'undefined' &&
      typeof ReadableStream !== 'undefined' &&
      typeof WritableStream !== 'undefined',
    defaultKind: () => 'websocket',
    kind: (port) => port?.kind || 'websocket',
    async requestPort() {
      return sharedPort;
    },
    async getPorts() {
      return [sharedPort];
    },
    async reconnect(port) {
      return port || sharedPort;
    },
    onConnect(callback) {
      // Device-attach events are not forwarded from Android to the page.
      // The page auto-connects on load and the Connect button works at any time.
    },
  };
})(globalThis);
