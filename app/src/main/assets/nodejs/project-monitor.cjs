'use strict';
// Preloaded in each project Node process, including npm lifecycle children.
// A listening event is attributable to this task; probing an arbitrary open
// localhost port alone must never mark another process as successfully started.
const fs = require('node:fs');
const net = require('node:net');
process.env.PATH = require('./project-exec-compat.cjs').prepareBins(process.env.PATH);
const file = process.env.KOREPLAY_TASK_CONTROL;
function event(value) {
  if (!file) return;
  try { fs.appendFileSync(file, JSON.stringify({ ...value, pid: process.pid }) + '\n'); }
  catch (_) { /* The application's log consumer may have stopped. */ }
}
event({ kind: 'node', version: process.version });
const originalEmit = net.Server.prototype.emit;
net.Server.prototype.emit = function (name, ...args) {
  if (name === 'listening') {
    const address = this.address();
    if (address && typeof address === 'object') event({ kind: 'port', port: address.port, address: address.address });
  }
  return Reflect.apply(originalEmit, this, [name, ...args]);
};
process.on('uncaughtExceptionMonitor', (error, origin) => {
  event({ kind: 'error', message: String(error && error.stack || error), origin });
});

// Android/Bionic getaddrinfo can return addrinfo entries whose ai_socktype
// is not SOCK_STREAM; Node's cares_wrap asserts on that and the whole npm
// install process aborts (AfterGetAddrInfo ai_socktype == 1). Route
// dns.lookup through c-ares resolve4/resolve6 instead, which never calls
// uv_getaddrinfo, so any dependency the project author adds later can still
// be installed on-device. Falls back to the original lookup only when
// c-ares cannot resolve (e.g. mDNS .local names).
try {
  const dns = require('node:dns');
  const originalLookup = dns.lookup;
  const publicDns = ['223.5.5.5', '119.29.29.29', '8.8.8.8'];
  let publicDnsTried = false;
  function lookup(hostname, options, callback) {
    if (typeof options === 'function') { callback = options; options = {}; }
    options = options || {};
    if (!hostname || net.isIP(hostname)) {
      return originalLookup(hostname, options, callback);
    }
    const family = options.family || 0;
    const finish = (addrs) => {
      const list = addrs.map((a) => ({ address: a, family: net.isIP(a) }));
      if (options.all) callback(null, list);
      else callback(null, list[0].address, list[0].family);
    };
    if (hostname === 'localhost') {
      return finish(family === 6 ? ['::1'] : ['127.0.0.1']);
    }
    const attempt = (retried) => {
      const fail = () => {
        if (!retried && !publicDnsTried) {
          // Android has no /etc/resolv.conf for c-ares; give it public
          // resolvers once, then retry before touching getaddrinfo.
          publicDnsTried = true;
          try { dns.setServers(publicDns); } catch (_) { /* keep going */ }
          return attempt(true);
        }
        originalLookup(hostname, options, callback);
      };
      if (family === 6) {
        dns.resolve6(hostname, (err, addrs) =>
          (!err && addrs && addrs.length) ? finish(addrs) : fail());
      } else {
        dns.resolve4(hostname, (err, addrs) => {
          if (!err && addrs && addrs.length) return finish(addrs);
          if (family === 4) return fail();
          dns.resolve6(hostname, (err6, addrs6) =>
            (!err6 && addrs6 && addrs6.length) ? finish(addrs6) : fail());
        });
      }
    };
    attempt(false);
  }
  dns.lookup = lookup;
  if (dns.promises && dns.promises.lookup) {
    dns.promises.lookup = (hostname, options) => new Promise((resolve, reject) => {
      lookup(hostname, options || {}, (err, address, fam) => {
        if (err) reject(err);
        else if (options && options.all) resolve(address);
        else resolve({ address, family: fam });
      });
    });
  }
} catch (_) { /* DNS bypass is best-effort; original lookup stays */ }
