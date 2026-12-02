'use strict';

class ApiError extends Error {
  constructor(status, message, sku = null) { super(message); this.status = status; this.sku = sku; }
}

async function api(path, body, key, expectedActor = null) {
  const options = {credentials: 'same-origin', headers: {}};
  if (body !== undefined) {
    options.method = 'POST';
    options.headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(body);
    if (key) options.headers['Idempotency-Key'] = key;
    if (expectedActor) options.headers['X-Expected-Actor'] = expectedActor;
  }
  const response = await fetch('/api/' + path, options);
  const data = await response.json();
  if (!response.ok) throw new ApiError(response.status, data.error || 'Request rejected', data.sku || null);
  return data;
}

class PendingWrite {
  constructor(store = null, initial = null) {
    this.store = store;
    this.pending = initial;
    this.busy = false;
  }
  _clearMatching(key) {
    if (this.pending && this.pending.key === key) this.pending = null;
    if (this.store) this.store.removeIfKey(key);
  }
  async _sendPending(send) {
    const attempt = this.pending;
    this.busy = true;
    try {
      const result = await send(attempt.path, attempt.body, attempt.key);
      this._clearMatching(attempt.key);
      return result;
    } catch (error) {
      const definiteRejection = error instanceof ApiError
        && error.status >= 400 && error.status < 500
        && error.status !== 401
        && !(error.status === 409 && error.message === 'ACCOUNT_CHANGED');
      if (definiteRejection) this._clearMatching(attempt.key);
      throw error;
    } finally { this.busy = false; }
  }
  async save(path, body, send) {
    if (this.busy) throw new Error('This operation is already being saved.');
    const content = JSON.stringify(body);
    if (this.pending && (this.pending.path !== path || this.pending.content !== content)) {
      throw new Error('A previous request for this form is still unconfirmed. Use "Retry original request" to resolve it first (if it was not submitted earlier, retrying will execute it once) before submitting different content.');
    }
    if (!this.pending) {
      const entry = {path, body: JSON.parse(content), content, key: crypto.randomUUID()};
      this.pending = entry;
      if (this.store) this.store.write(entry);
    }
    return this._sendPending(send);
  }
  async retryPending(send) {
    if (this.busy) throw new Error('This operation is already being saved.');
    if (!this.pending) throw new Error('There is no unconfirmed request to retry.');
    return this._sendPending(send);
  }
  clear() {
    const key = this.pending ? this.pending.key : null;
    this.pending = null;
    if (this.store && key) this.store.removeIfKey(key);
  }
}

async function saveAndRefresh(write, path, body, send, refresh, saved) {
  const result = await write.save(path, body, send);
  saved(result);
  try { await refresh(); return 'Saved. Records refreshed.'; }
  catch (error) {
    if (error instanceof ApiError && error.status === 401) throw error;
    return 'Saved. The records could not be refreshed. Use Refresh records to load them again.';
  }
}

function parseLines(value) {
  const rawLines = value.trim().split(/\r?\n/).map(line => line.trim()).filter(Boolean);
  if (rawLines.length === 0) throw new Error('Enter at least one order line as SKU,quantity.');
  const lines = rawLines.map(line => {
    const fields = line.split(',').map(x => x.trim());
    if (fields.length !== 2 || !fields[0] || !/^[1-9][0-9]*$/.test(fields[1])) {
      throw new Error('Use SKU,quantity on each line. Quantities must be positive whole numbers.');
    }
    return {sku: fields[0], quantity: Number(fields[1])};
  });
  if (lines.length > 20) throw new Error('An order can contain at most 20 lines.');
  return lines;
}

function validateProductQuery(value) {
  const trimmed = String(value || '').trim();
  if (trimmed.length > 100) throw new ApiError(400, 'INVALID_QUERY');
  return trimmed;
}

function validateTokenQuery(value) {
  const trimmed = validateProductQuery(value);
  if (trimmed && trimmed.split(/\s+/).length > 8) throw new ApiError(400, 'INVALID_QUERY');
  return trimmed;
}

function errorText(error) {
  const sku = error && error.sku ? ' (' + error.sku + ')' : '';
  return ({
    PRODUCT_HAS_STOCK: 'Clear the stock and resolve reservations before deleting this product.',
    INSUFFICIENT_AVAILABLE_STOCK: 'The quantity is greater than the available stock. Reserved stock cannot be deleted.',
    INSUFFICIENT_STOCK: error && error.sku ? 'Insufficient available stock for ' + error.sku + '.' : 'Insufficient available stock for one or more order lines.',
    PRODUCT_NOT_FOUND: 'No active product was found for this SKU' + sku + '.',
    DUPLICATE_SKU: 'Each SKU can appear only once per order' + sku + '.',
    SKU_EXISTS: 'This SKU has already been used. Choose a different SKU.',
    INVALID_SKU: 'Invalid SKU format. Use 1-40 uppercase letters, digits, hyphens or underscores.',
    INVALID_NAME: 'Product name must be 1-100 characters.',
    INVALID_THRESHOLD: 'Threshold must be a whole number from 0 to 1,000,000,000.',
    INVALID_QUANTITY: 'Quantity must be a whole number from 1 to 1,000,000,000.',
    INVALID_QUERY: 'Search text must be at most 100 characters (and at most 8 words for ledger search).',
    INVALID_LINES: 'Enter 1 to 20 valid order lines.',
    STOCK_LIMIT: 'Stock total cannot exceed 1,000,000,000 units.',
    ORDER_FINAL: 'This order is already finalized and cannot be changed.',
    STALE_VERSION: 'This order was updated elsewhere. Refresh records and try again.',
    INVALID_CREDENTIALS: 'Invalid username or password.',
    SIGN_IN_REQUIRED: 'Session expired. Please sign in again.',
    ACCOUNT_CHANGED: 'Your signed-in account changed in another tab. The screen has been updated; review before retrying.',
    FORBIDDEN: 'Your role does not have permission for this action.',
    KEY_REUSED_WITH_DIFFERENT_CONTENT: 'This retry key was already used with different content.'
  }[error.message] || error.message);
}

if (typeof document !== 'undefined') {
  const SESSION_SIGNAL_KEY = 'wms.session.signal';
  const PENDING_PREFIX = 'wms.pending.v1:';
  const byId = id => document.getElementById(id);
  let actor = null;
  let generation = 0;
  let refreshVersion = 0;
  let tabStorageAvailable = true;
  const writes = new Map();

  const storageKeyFor = (username, writeKey) => PENDING_PREFIX + encodeURIComponent(username) + ':' + writeKey;
  const parseStoredPending = raw => {
    try {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed.path === 'string' && typeof parsed.key === 'string' && typeof parsed.content === 'string' && parsed.body && typeof parsed.body === 'object') {
        return {path: parsed.path, body: parsed.body, content: parsed.content, key: parsed.key};
      }
    } catch (_) {}
    return null;
  };
  const createPendingStore = (username, writeKey) => {
    const fullKey = storageKeyFor(username, writeKey);
    return {
      write(entry) {
        try {
          sessionStorage.setItem(fullKey, JSON.stringify({path: entry.path, body: entry.body, content: entry.content, key: entry.key}));
          tabStorageAvailable = true;
        } catch (_) {
          tabStorageAvailable = false;
        }
      },
      removeIfKey(expectedKey) {
        try {
          const current = parseStoredPending(sessionStorage.getItem(fullKey));
          if (current && current.key === expectedKey) sessionStorage.removeItem(fullKey);
        } catch (_) {
          tabStorageAvailable = false;
        }
      }
    };
  };
  const writeFor = key => {
    if (!writes.has(key)) {
      const store = actor ? createPendingStore(actor.username, key) : null;
      writes.set(key, new PendingWrite(store));
    }
    return writes.get(key);
  };
  const describePending = entry => {
    const b = entry.body || {};
    if (entry.path === 'receipts') return 'Receive stock: ' + b.sku + ' x ' + b.quantity;
    if (entry.path === 'stock/delete') return 'Delete stock: ' + b.sku + ' x ' + b.quantity;
    if (entry.path === 'products') return 'Create product: ' + b.sku + ' (' + b.name + ')';
    if (entry.path === 'products/delete') return 'Delete product: ' + b.sku;
    if (entry.path === 'orders' && Array.isArray(b.lines)) return 'Reserve order: ' + b.lines.map(l => l.sku + ' x ' + l.quantity).join(', ');
    const m = /^orders\/([0-9]+)\/(dispatch|cancel)$/.exec(entry.path);
    if (m) return (m[2] === 'dispatch' ? 'Dispatch' : 'Cancel') + ' order #' + m[1];
    return entry.path;
  };
  const renderPendingPanel = () => {
    const panel = byId('pending-panel');
    const list = byId('pending-list');
    const items = [];
    if (actor) {
      for (const [key, write] of writes.entries()) {
        if (write.pending) items.push([key, write.pending]);
      }
    }
    panel.hidden = items.length === 0;
    const fragment = document.createDocumentFragment();
    for (const [key, entry] of items) {
      const li = document.createElement('li');
      li.className = 'pending-item';
      const label = document.createElement('span');
      label.textContent = describePending(entry);
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.textContent = 'Retry original request';
      btn.addEventListener('click', () => retryPendingWrite(key, btn));
      li.append(label, btn);
      fragment.append(li);
    }
    list.replaceChildren(fragment);
  };
  const hydratePendingFor = username => {
    const prefix = PENDING_PREFIX + encodeURIComponent(username) + ':';
    try {
      const keys = [];
      for (let i = 0; i < sessionStorage.length; i++) {
        const k = sessionStorage.key(i);
        if (k && k.startsWith(prefix)) keys.push(k);
      }
      for (const fullKey of keys) {
        const writeKey = fullKey.slice(prefix.length);
        const parsed = parseStoredPending(sessionStorage.getItem(fullKey));
        if (parsed) {
          writes.set(writeKey, new PendingWrite(createPendingStore(username, writeKey), parsed));
        } else {
          sessionStorage.removeItem(fullKey);
        }
      }
      tabStorageAvailable = true;
    } catch (_) {
      tabStorageAvailable = false;
    }
  };
  const storageHint = () => tabStorageAvailable
    ? ''
    : '\nTab storage is unavailable; if you leave or reload this page, check the Stock ledger before retrying.';
  const broadcastSession = user => {
    try {
      localStorage.setItem(SESSION_SIGNAL_KEY, JSON.stringify({
        username: user ? user.username : null,
        role: user ? user.role : null,
        at: Date.now()
      }));
    } catch (_) {}
  };
  const notify = (text, error = false, pendingKey = null) => {
    const notice = byId('notice');
    notice.className = error ? 'error' : '';
    notice.replaceChildren(document.createTextNode(text));
    if (pendingKey && writes.has(pendingKey) && writes.get(pendingKey).pending) {
      const retry = document.createElement('button');
      retry.type = 'button';
      retry.className = 'notice-action';
      retry.textContent = 'Retry original request';
      retry.addEventListener('click', () => retryPendingWrite(pendingKey, retry));
      notice.append(retry);
    }
  };
  const resetWorkspaceControls = () => {
    for (const id of ['products', 'orders', 'movements']) byId(id).replaceChildren();
    for (const id of ['products-empty', 'orders-empty', 'movements-empty']) byId(id).hidden = true;
    for (const id of ['product-form', 'delete-product-form', 'receipt-form', 'delete-stock-form', 'order-form', 'search', 'orders-search', 'movements-search']) byId(id).reset();
  };
  const setActor = user => {
    const changed = !actor || !user || actor.username !== user.username || actor.role !== user.role;
    generation++;
    refreshVersion++;
    actor = user;
    if (byId('confirmation').open) byId('confirmation').close('no');
    // Drop in-memory PendingWrite instances without erasing unconfirmed entries in sessionStorage.
    writes.clear();
    byId('login-panel').hidden = !!user;
    byId('workspace').hidden = !user;
    byId('logout').hidden = !user;
    byId('catalogue').hidden = user?.role !== 'MANAGER';
    byId('operations').hidden = !user || user.role === 'VIEWER';
    byId('account').textContent = user ? user.username + ' / ' + user.role : '';
    if (!user || changed) resetWorkspaceControls();
    if (user) hydratePendingFor(user.username);
    renderPendingPanel();
  };
  const updateOrderRowInPlace = order => {
    if (!order) return;
    const row = byId('orders').querySelector('tr[data-order-id="' + order.id + '"]');
    if (!row) return;
    const statusCell = row.querySelector('[data-col="status"]');
    const versionCell = row.querySelector('[data-col="version"]');
    const actionsCell = row.querySelector('[data-col="actions"]');
    if (statusCell) statusCell.textContent = order.status;
    if (versionCell) versionCell.textContent = String(order.version);
    if (actionsCell) actionsCell.replaceChildren();
  };
  const syncSession = async (epoch, reason = null) => {
    try {
      const me = await api('me');
      if (epoch !== generation) return;
      const changed = !actor || actor.username !== me.username || actor.role !== me.role;
      setActor(me);
      const nextEpoch = generation;
      if (reason || changed) notify(reason || ('Account changed in another tab to ' + me.username + ' (' + me.role + ').'), true);
      try { await refresh(); }
      catch (error) { if (!handleAuthError(error, nextEpoch) && nextEpoch === generation) notify(errorText(error), true); }
    } catch (error) {
      if (epoch !== generation) return;
      if (error instanceof ApiError && error.status === 401) {
        if (actor) { setActor(null); notify(errorText(error), true); }
      } else {
        notify(errorText(error), true);
      }
    }
  };
  const handleAuthError = (error, epoch, savedBeforeExpiry = false) => {
    if (!(error instanceof ApiError)) return false;
    if (error.status === 401) {
      if (epoch === generation && actor) {
        setActor(null);
        notify(
          savedBeforeExpiry
            ? 'Saved, but your session ended before records refreshed. Please sign in again.'
            : errorText(error),
          true
        );
      }
      return true;
    }
    if (error.status === 409 && error.message === 'ACCOUNT_CHANGED') {
      if (epoch === generation) syncSession(epoch, errorText(error));
      return true;
    }
    return false;
  };
  const cell = (row, value) => { const td = document.createElement('td'); td.textContent = String(value); row.append(td); return td; };
  const table = (id, rows, render) => {
    const fragment = document.createDocumentFragment();
    for (const item of rows) { const row = document.createElement('tr'); render(row, item); fragment.append(row); }
    byId(id).replaceChildren(fragment);
    const empty = byId(id + '-empty');
    if (empty) empty.hidden = rows.length > 0;
  };
  const renderTables = (products, orders, movements) => {
    table('products', products, (row, p) => {
      [p.sku, p.name, p.onHand, p.reserved, p.available, p.threshold].forEach(v => cell(row, v));
      cell(row, p.lowStock ? 'Low stock' : 'In stock').className = p.lowStock ? 'low' : '';
    });
    table('orders', orders, (row, order) => {
      row.dataset.orderId = String(order.id);
      cell(row, order.id);
      cell(row, order.lines.map(l => l.sku + ' x ' + l.quantity).join(', '));
      cell(row, order.status).dataset.col = 'status';
      cell(row, order.version).dataset.col = 'version';
      cell(row, order.createdBy);
      const actions = cell(row, '');
      actions.dataset.col = 'actions';
      if (actor && actor.role !== 'VIEWER' && order.status === 'RESERVED') {
        const buttons = [];
        for (const action of ['dispatch', 'cancel']) {
          const button = document.createElement('button');
          button.textContent = action === 'dispatch' ? 'Dispatch' : 'Cancel';
          buttons.push(button);
          actions.append(button);
          button.addEventListener('click', () => perform(
            'order-' + order.id,
            'orders/' + order.id + '/' + action,
            {version: order.version},
            buttons,
            null
          ));
        }
      }
    });
    table('movements', movements, (row, m) => [m.id, m.sku, m.type, m.quantity, m.orderId || '-', m.actor, m.createdAt].forEach(v => cell(row, v)));
  };
  async function refresh() {
    const epoch = generation;
    const version = ++refreshVersion;
    const prodQ = validateProductQuery(new FormData(byId('search')).get('q') || '');
    const ordQ = validateProductQuery(new FormData(byId('orders-search')).get('q') || '');
    const ledgerQ = validateTokenQuery(new FormData(byId('movements-search')).get('q') || '');
    const [me, products, orders, movements] = await Promise.all([
      api('me'),
      api('products?q=' + encodeURIComponent(prodQ)),
      api('orders?q=' + encodeURIComponent(ordQ)),
      api('movements?q=' + encodeURIComponent(ledgerQ))
    ]);
    if (epoch !== generation || version !== refreshVersion) return;
    if (!actor || me.username !== actor.username || me.role !== actor.role) {
      setActor(me);
      notify('Account changed in another tab to ' + me.username + ' (' + me.role + ').', true);
    }
    renderTables(products, orders, movements);
  }
  async function retryPendingWrite(key, button) {
    const epoch = generation;
    const expected = actor ? actor.username : null;
    const write = writeFor(key);
    if (!write.pending) { renderPendingPanel(); return; }
    let wasSaved = false;
    button.disabled = true;
    try {
      const result = await write.retryPending((p, b, k) => api(p, b, k, expected));
      wasSaved = true;
      if (epoch === generation) {
        refreshVersion++;
        renderPendingPanel();
        if (result && result.order) updateOrderRowInPlace(result.order);
        notify('Original request confirmed (applied once).');
      }
      try {
        await refresh();
        if (epoch === generation) notify('Original request confirmed (applied once). Records refreshed.');
      } catch (error) {
        if (error instanceof ApiError && error.status === 401) throw error;
        if (epoch === generation) notify('Original request confirmed (applied once). The records could not be refreshed. Use Refresh records to load them again.');
      }
    } catch (error) {
      if (epoch === generation) renderPendingPanel();
      if (handleAuthError(error, epoch, wasSaved)) return;
      if (epoch === generation) {
        const uncertain = !!write.pending;
        notify(
          errorText(error) + (uncertain ? '\nConnection interrupted while retrying. Click "Retry original request" again (if it was not submitted earlier, retrying will execute it once; if already saved, it will not be applied twice).' + storageHint() : ''),
          true,
          uncertain ? key : null
        );
      }
    } finally {
      if (button.isConnected) button.disabled = false;
    }
  }
  async function perform(key, path, body, controls, form) {
    const epoch = generation;
    const expected = actor ? actor.username : null;
    const buttons = Array.isArray(controls) ? controls : [controls];
    const write = writeFor(key);
    let wasSaved = false;
    buttons.forEach(b => { b.disabled = true; });
    try {
      const message = await saveAndRefresh(
        write,
        path,
        body,
        (p, b, k) => api(p, b, k, expected),
        refresh,
        result => {
          wasSaved = true;
          if (epoch === generation) {
            refreshVersion++;
            renderPendingPanel();
            if (result && result.order) updateOrderRowInPlace(result.order);
            notify('Saved.');
            if (form) form.reset();
          }
        }
      );
      if (epoch === generation) notify(message);
    } catch (error) {
      if (epoch === generation) renderPendingPanel();
      if (handleAuthError(error, epoch, wasSaved)) return;
      if (epoch === generation) {
        const uncertain = !!write.pending;
        notify(
          errorText(error) + (uncertain ? '\nConnection interrupted while saving. Click "Retry original request" to resend the exact same request with its original key (if it did not reach the server earlier, retrying will execute it once; if already saved, it will not be applied twice).' + storageHint() : ''),
          true,
          uncertain ? key : null
        );
      }
    } finally {
      buttons.forEach(b => { if (b.isConnected) b.disabled = false; });
    }
  }
  function confirmDeletion(message) {
    const dialog = byId('confirmation');
    if (dialog.open) return Promise.resolve(false);
    byId('confirmation-message').textContent = message;
    dialog.returnValue = 'no';
    return new Promise(resolve => {
      dialog.addEventListener('close', () => resolve(dialog.returnValue === 'yes'), {once: true});
      dialog.showModal();
    });
  }
  byId('login').addEventListener('submit', async event => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button');
    button.disabled = true;
    const startEpoch = generation;
    let postLoginEpoch = startEpoch;
    try {
      const user = await api('login', Object.fromEntries(new FormData(form)));
      if (startEpoch !== generation) return;
      setActor(user);
      broadcastSession(user);
      postLoginEpoch = generation;
      form.reset();
      notify('Signed in.');
      await refresh();
    } catch (error) {
      if (!handleAuthError(error, postLoginEpoch) && (postLoginEpoch === generation || startEpoch === generation)) {
        notify(errorText(error), true);
      }
    } finally {
      button.disabled = false;
    }
  });
  byId('logout').addEventListener('click', async () => {
    const epoch = generation;
    try { await api('logout', {}); }
    catch (error) {
      if (!(error instanceof ApiError && error.status === 401)) {
        if (epoch === generation) notify(errorText(error), true);
        return;
      }
    }
    if (epoch === generation) {
      setActor(null);
      broadcastSession(null);
      notify('Signed out.');
    }
  });
  byId('refresh').addEventListener('click', () => {
    const epoch = generation;
    refresh()
      .then(() => { if (epoch === generation) notify('Records refreshed.'); })
      .catch(e => { if (!handleAuthError(e, epoch) && epoch === generation) notify(errorText(e), true); });
  });
  for (const id of ['search', 'orders-search', 'movements-search']) {
    byId(id).addEventListener('submit', event => {
      event.preventDefault();
      const epoch = generation;
      refresh().catch(e => { if (!handleAuthError(e, epoch) && epoch === generation) notify(errorText(e), true); });
    });
  }
  for (const [id, path] of [['product-form', 'products'], ['delete-product-form', 'products/delete'], ['receipt-form', 'receipts'], ['delete-stock-form', 'stock/delete'], ['order-form', 'orders']]) {
    byId(id).addEventListener('submit', async event => {
      event.preventDefault();
      try {
        const form = event.currentTarget;
        const values = Object.fromEntries(new FormData(form));
        let body = values;
        if (path === 'orders') body = {lines: parseLines(values.lines)};
        else if (path !== 'products/delete') { const field = path === 'products' ? 'threshold' : 'quantity'; body[field] = Number(body[field]); }
        if (path === 'products/delete' || path === 'stock/delete') {
          const epoch = generation;
          const expected = actor ? actor.username : null;
          let message = path === 'products/delete' ? 'Delete product ' + values.sku + '?' : 'Delete ' + body.quantity + ' units of stock for ' + values.sku + '?';
          if (path === 'stock/delete' && actor && actor.role === 'CLERK') message += '\n(Please confirm with a manager before deleting stock.)';
          if (!await confirmDeletion(message) || epoch !== generation || !actor || actor.username !== expected) return;
        }
        await perform(id, path, body, form.querySelector('button'), form);
      } catch (error) { notify(errorText(error), true); }
    });
  }
  window.addEventListener('storage', event => {
    if (event.key !== SESSION_SIGNAL_KEY || !event.newValue) return;
    try {
      const signal = JSON.parse(event.newValue);
      if (!signal.username) {
        if (actor) { setActor(null); notify('Signed out in another tab.', true); }
      } else if (!actor || actor.username !== signal.username || actor.role !== signal.role) {
        syncSession(generation, 'Account changed in another tab to ' + signal.username + ' (' + signal.role + ').');
      }
    } catch (_) {}
  });
  const bootEpoch = generation;
  api('me').then(async user => {
    if (bootEpoch !== generation) return;
    setActor(user);
    const postBootEpoch = generation;
    try { await refresh(); }
    catch (error) { if (!handleAuthError(error, postBootEpoch) && postBootEpoch === generation) notify(errorText(error), true); }
  }).catch(error => {
    if (bootEpoch === generation && !(error instanceof ApiError && error.status === 401)) notify(errorText(error), true);
  });
}

if (typeof module !== 'undefined') module.exports = {ApiError, PendingWrite, saveAndRefresh, parseLines, errorText, validateProductQuery, validateTokenQuery};
