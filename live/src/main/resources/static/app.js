'use strict';

const $ = id => document.getElementById(id);
const ROWS = 21;
const SPEEDS = [1, 2, 5, 10, 30, 100];

let view = null;       // the latest AccountView from the server
let symbol = null;     // the instrument on screen
let speed = 1;
let connected = false;
let client = null;
const centre = {};     // the middle price of each ladder, moved only when the market gets near an edge

// --- small helpers ---------------------------------------------------------------------

function el(tag, className, text) {
  const e = document.createElement(tag);
  if (className) e.className = className;
  if (text !== undefined) e.textContent = text;
  return e;
}

function setText(e, text) { if (e.textContent !== text) e.textContent = text; }

const dollars = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' });

function money(e, cents, signed) {
  setText(e, (signed && cents > 0 ? '+' : '') + dollars.format(cents / 100));
  e.classList.toggle('neg', cents < 0);
}

const priceText = (i, ticks) => (ticks * Number(i.tickSize)).toFixed(i.decimals);
const timeText = (ms, digits) => new Date(ms).toISOString().slice(11, digits ? 19 + 1 + digits : 19);
const instrument = name => view.instruments.find(i => i.symbol === name);
const friendly = name => name.replace(/^practice-market/, 'Practice market');
const verb = side => side === 'BUY' ? 'Buy' : 'Sell';
const TYPES = { MARKET: 'at market', LIMIT: 'limit', IOC: 'IOC', FOK: 'FOK', STOP: 'stop', STOP_LIMIT: 'stop limit', TRAILING_STOP: 'trailing stop' };

/** Whole ticks, or an explanation of why not. */
function toTicks(i, text, what) {
  const n = Number(text);
  if (text.trim() === '' || !Number.isFinite(n)) throw new Error(`Enter ${what}`);
  const ticks = Math.round(n / Number(i.tickSize));
  if (Math.abs(ticks * Number(i.tickSize) - n) > Number(i.tickSize) * 1e-6) throw new Error(`${i.symbol} prices move in steps of ${i.tickSize}`);
  return ticks;
}

async function call(method, path, body) {
  let response;
  try {
    response = await fetch('/api' + path, {
      method,
      headers: body ? { 'Content-Type': 'application/json' } : {},
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new Error('The simulator isn\u2019t answering. Check that it is still running');
  }
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.message || `The simulator replied ${response.status}`);
  return data;
}

function say(text, bad) {
  $('message').textContent = text;
  $('message').classList.toggle('bad', !!bad);
}

// --- choosing a session ------------------------------------------------------------------

async function showLobby() {
  if (client) client.deactivate();
  client = null;
  view = null;
  symbol = null;
  history.replaceState(null, '', location.pathname);
  $('desk').hidden = true;
  $('lobby').hidden = false;
  document.title = 'Day Trading Simulator';
  $('lobbyMessage').textContent = '';
  $('dataSets').replaceChildren(); // never show an old list while the new one loads
  $('savedSection').hidden = true;
  try {
    const c = await call('GET', '/catalog');
    $('dataSets').replaceChildren(...c.dataSets.map(d => choice(
      d.practice ? 'Practice market' : d.name,
      d.practice ? 'ES and NQ with invented prices' : `Imported data, ${d.events.toLocaleString('en-US')} market events`,
      'Start', () => call('POST', '/sessions', { dataSet: d.name }))));
    $('savedSection').hidden = c.accounts.length === 0;
    $('saved').replaceChildren(...c.accounts.map(a => choice(
      friendly(a.name),
      `${a.finished ? 'Finished' : Math.floor(a.progress * 100) + '% through'}, equity ${dollars.format(a.equity / 100)}`,
      a.finished ? 'Look back' : 'Carry on', () => call('POST', `/sessions/${a.id}/open`))));
  } catch (e) {
    $('lobbyMessage').textContent = e.message;
  }
}

function choice(title, detail, action, open) {
  const li = el('li');
  const button = el('button', 'strong', action);
  button.setAttribute('aria-label', `${action}: ${title}`);
  button.onclick = async () => {
    button.disabled = true;
    $('lobbyMessage').textContent = 'Opening\u2026';
    try {
      enter(await open());
    } catch (e) {
      $('lobbyMessage').textContent = e.message;
      button.disabled = false;
    }
  };
  li.append(el('strong', '', title), el('small', '', detail), button);
  return li;
}

function enter(first) {
  $('lobby').hidden = true;
  $('desk').hidden = false;
  history.replaceState(null, '', '#' + first.accountId);
  view = null;
  symbol = first.instruments[0].symbol;
  speed = first.speed;
  say('');
  show(first);
  connect(first.accountId);
}

// --- live updates ------------------------------------------------------------------------

function connect(id) {
  client = new StompJs.Client({ brokerURL: `ws://${location.host}/live`, reconnectDelay: 1000 });
  const mine = client;
  client.onConnect = async () => {
    mine.subscribe(`/topic/accounts/${id}`, m => { if (mine === client) show(JSON.parse(m.body)); });
    try {
      // Anything that changed while we were away. If the simulator restarted, this reopens the last save.
      const now = await call('POST', `/sessions/${id}/open`);
      if (mine !== client) return;
      view = null;
      connected = true;
      show(now);
    } catch (e) {
      if (mine === client) say(e.message, true);
    }
  };
  client.onWebSocketClose = () => {
    if (mine !== client) return;
    connected = false;
    if (view) draw();
  };
  client.activate();
}

function show(next) {
  if (view && next.accountId === view.accountId && next.seq <= view.seq) return; // older than what is on screen
  view = next;
  draw();
}

// --- drawing -----------------------------------------------------------------------------

function draw() {
  const i = instrument(symbol);
  const playing = view.state === 'PLAYING';
  const over = view.state === 'FINISHED' || view.state === 'FAILED';

  document.title = `${friendly(view.name)}, Day Trading Simulator`;
  setText($('name'), friendly(view.name));
  setText($('source'), view.practice ? 'Invented prices' : 'Imported data. Keep pictures of it private');
  setText($('clock'), timeText(view.clockMillis) + ' UTC');
  setText($('play'), view.state === 'FINISHED' ? 'Finished' : playing ? 'Pause' : 'Play');
  $('play').disabled = $('step').disabled = over || !connected;
  const done = 100 * view.event / view.eventCount;
  document.querySelector('.progress i').style.width = done + '%';
  document.querySelector('.progress').setAttribute('aria-valuenow', Math.round(done));
  for (const b of $('speeds').children) b.setAttribute('aria-pressed', Number(b.dataset.speed) === speed);

  const trouble = view.problem || (connected ? '' : 'Connecting to the simulator\u2026');
  $('problem').hidden = !trouble;
  setText($('problem'), trouble);

  drawTabs();
  drawLadder(i, over);
  drawOrders(over);
  drawMoney(i, over);
  for (const b of document.querySelectorAll('.sides button')) b.disabled = over || !connected;
}

function drawTabs() {
  const names = view.instruments.map(i => i.symbol);
  if ($('tabs').childElementCount !== names.length) {
    $('tabs').replaceChildren(...names.map(name => {
      const b = el('button', '', name);
      b.onclick = () => {
        symbol = name;
        for (const f of ['limit', 'trigger', 'trail']) $(f).value = '';
        fillPrices();
        draw();
      };
      return b;
    }));
  }
  for (const b of $('tabs').children) b.setAttribute('aria-pressed', b.textContent === symbol);
}

const rows = [];

function buildLadder() {
  for (let n = 0; n < ROWS; n++) {
    const row = el('div', 'row');
    const cells = { buys: el('span', 'mine'), bid: cell('bid', 'BUY'), price: el('span', 'price'), ask: cell('ask', 'SELL'), sells: el('span', 'mine') };
    row.append(cells.buys, cells.bid, cells.price, cells.ask, cells.sells);
    $('rows').append(row);
    rows.push(cells);
  }
}

function cell(className, side) {
  const b = el('button', className);
  b.type = 'button';
  b.append(el('i', 'bar'), el('span'));
  // The price under the pointer can change between pressing and letting go. What was pressed is what counts.
  let pressed = null;
  b.onpointerdown = () => { pressed = [symbol, Number(b.dataset.price)]; };
  b.onclick = () => {
    const [name, price] = pressed || [symbol, Number(b.dataset.price)];
    pressed = null;
    send({ symbol: name, side, type: 'LIMIT', limit: price });
  };
  return b;
}

function drawLadder(i, over) {
  const bids = new Map(i.bids.map(l => [l.price, l.qty])), asks = new Map(i.asks.map(l => [l.price, l.qty]));
  const bid = i.bids[0]?.price, ask = i.asks[0]?.price;
  let middle = bid !== undefined && ask !== undefined ? Math.floor((bid + ask) / 2) : bid ?? ask ?? i.last ?? 0;
  if (ask - bid > ROWS - 4) middle = i.position < 0 ? ask : bid; // too wide to show both, so show where you would close
  if (!(i.symbol in centre) || Math.abs(centre[i.symbol] - middle) > 4) centre[i.symbol] = middle;
  const most = Math.max(1, ...bids.values(), ...asks.values());
  const mine = {};
  for (const o of view.orders) {
    if (!o.open || o.symbol !== i.symbol || o.limit === null || o.ahead === null) continue;
    const key = o.side + o.limit;
    mine[key] = (mine[key] || 0) + o.qty - o.filled;
  }
  rows.forEach((r, n) => {
    const price = centre[i.symbol] + (ROWS - 1) / 2 - n;
    setText(r.price, priceText(i, price));
    r.price.classList.toggle('last', price === i.last);
    fillCell(r.bid, i, price, bids.get(price), most, 'Buy', over || (ask !== undefined && price >= ask));
    fillCell(r.ask, i, price, asks.get(price), most, 'Sell', over || (bid !== undefined && price <= bid));
    own(r.buys, mine['BUY' + price]);
    own(r.sells, mine['SELL' + price]);
  });
}

function fillCell(b, i, price, qty, most, word, disabled) {
  b.dataset.price = price;
  b.disabled = disabled || !connected;
  b.setAttribute('aria-label', `${word} at ${priceText(i, price)}. ${qty || 0} waiting`);
  setText(b.lastChild, qty ? String(qty) : '');
  b.firstChild.style.width = 100 * (qty || 0) / most + '%';
}

function own(e, qty) {
  if (!qty) { if (e.firstChild) e.replaceChildren(); return; }
  if (!e.firstChild) e.append(el('b'));
  setText(e.firstChild, String(qty));
}

function describe(o) {
  const i = instrument(o.symbol);
  const parts = [verb(o.side), o.qty, o.symbol, TYPES[o.type]];
  if (o.trigger !== null) parts.push(priceText(i, o.trigger));
  if (o.limit !== null) parts.push((o.type === 'STOP_LIMIT' ? 'then ' : '') + priceText(i, o.limit));
  return parts.join(' ');
}

const workingItems = new Map();

function drawOrders(over) {
  const open = view.orders.filter(o => o.open);
  $('noneWorking').hidden = open.length > 0;
  for (const [id, item] of workingItems) {
    if (!open.some(o => o.id === id)) { item.remove(); workingItems.delete(id); }
  }
  for (const o of open) {
    let item = workingItems.get(o.id);
    if (!item) {
      item = el('li');
      const line = el('div', 'line'), what = el('span', 'side-' + o.side), cancel = el('button', '', 'Cancel');
      cancel.onclick = () => act(() => call('DELETE', `/sessions/${view.accountId}/orders/${o.id}`), 'Cancel sent');
      line.append(what, cancel);
      const queue = el('div', 'queue');
      queue.append(el('i', 'ahead'), el('i', 'you'));
      item.append(line, queue, el('small'));
      workingItems.set(o.id, item);
      $('working').prepend(item);
    }
    const [line, queue, note] = item.children;
    setText(line.firstChild, describe(o));
    line.lastChild.disabled = o.cancelling || over || !connected;
    line.lastChild.setAttribute('aria-label', 'Cancel: ' + describe(o));
    queue.hidden = o.ahead === null;
    if (o.ahead !== null) {
      queue.firstChild.style.width = `calc((100% - 14px) * ${o.aheadAtJoin ? o.ahead / o.aheadAtJoin : 0})`;
    }
    setText(note, status(o));
  }
  const finished = view.orders.filter(o => !o.open);
  const key = finished.map(o => o.id + o.status).join();
  if ($('finished').dataset.key !== key) {
    $('finished').dataset.key = key;
    $('finished').replaceChildren(...finished.map(o => {
      const li = el('li');
      const word = { FILLED: 'Filled', CANCELED: 'Cancelled', REJECTED: 'Refused', EXPIRED: 'Expired' }[o.status];
      li.append(el('span', '', `${o.broker ? 'Margin call. ' : ''}${word}: ${describe(o)}`));
      const why = o.status === 'FILLED' || o.reason === 'user cancel' ? '' : priceInWords(o);
      const part = o.filled > 0 && o.filled < o.qty ? `${o.filled} of ${o.qty} filled. ` : '';
      if (part || why) li.append(el('small', '', part + why));
      return li;
    }));
  }
}

const priceInWords = o => o.reason ? o.reason[0].toUpperCase() + o.reason.slice(1) : '';

function status(o) {
  const some = o.filled > 0 ? `${o.filled} of ${o.qty} filled. ` : '';
  if (o.cancelling) return some + 'Cancel is on its way to the exchange';
  if (o.status === 'PENDING_NEW') return 'On its way to the exchange' + (view.state === 'PLAYING' ? '' : '. Press Play or Step to move time on');
  if (o.ahead !== null) {
    return some + (o.ahead === 0 ? 'You are at the front of the queue' : `${o.ahead} contract${o.ahead === 1 ? '' : 's'} ahead of you` + (o.ahead < o.aheadAtJoin ? `, down from ${o.aheadAtJoin}` : ''));
  }
  return some + 'Waiting for the stop price';
}

// Nothing to say while the price is an ordinary one.
const VALUED = {
  MID: () => '',
  HELD: () => 'The spread has just widened. Using the last normal price for a few seconds.',
  CLOSING_PRICE: side => `The spread is still wide. Valued at the best ${side}, where you could close now.`,
  NO_PRICE: side => `There are no ${side}s, so you can\u2019t close or add risk. Valued at the last price there was.`,
};

function drawMoney(i, over) {
  const m = view.money;
  const size = Math.abs(i.position);
  setText($('position'), size === 0 ? `No ${i.symbol} position` : `${i.position > 0 ? 'Long' : 'Short'} ${size} ${i.symbol}`);
  setText($('valued'), size === 0 ? '' : VALUED[i.markBasis](i.position > 0 ? 'bid' : 'offer'));
  if (size === 0) {
    setText($('open'), '');
    $('open').classList.remove('neg');
  } else {
    const cents = Math.round((i.mark - i.averageEntry) * i.position * i.tickValue);
    setText($('open'), `from ${(i.averageEntry * Number(i.tickSize)).toFixed(i.decimals)}, now ${cents > 0 ? '+' : ''}${dollars.format(cents / 100)}`);
    $('open').classList.toggle('neg', cents < 0);
  }
  $('flat').disabled = over || !connected || i.closing || (size === 0 && !view.orders.some(o => o.open && o.symbol === i.symbol));
  setText($('flat'), i.closing ? 'Closing\u2026' : size === 0 ? 'Cancel all orders' : 'Close position');
  money($('equity'), m.equity);
  money($('today'), m.today, true);
  money($('realized'), m.realized, true);
  money($('unrealized'), m.unrealized, true);
  money($('fees'), m.fees);
  money($('margin'), m.marginUsed);
  money($('reserved'), m.marginReserved);
  money($('power'), m.buyingPower);

  list($('fills'), view.fills, f => f.id, f => [timeText(f.millis), verb(f.side), `${f.qty} ${f.symbol} at ${priceText(instrument(f.symbol), f.price)}`,
    f.realized === 0 ? '' : (f.realized > 0 ? '+' : '') + dollars.format(f.realized / 100), f.side], 'Nothing yet');
  list($('trades'), i.trades, t => `${t.millis}/${t.price}/${t.qty}`, t => [timeText(t.millis), t.side ? verb(t.side) : '', `${t.qty} at ${priceText(i, t.price)}`, '', t.side], 'Nothing yet');
}

function list(e, items, id, columns, none) {
  const key = symbol + items.map(id).join();
  if (e.dataset.key === key) return;
  e.dataset.key = key;
  e.replaceChildren(...items.map(item => {
    const [when, side, what, extra, colour] = columns(item);
    const li = el('li');
    li.append(el('span', 'when', when), el('span', colour ? 'side-' + colour : '', side), el('span', '', what), el('span', extra.startsWith('-') ? 'neg' : '', extra));
    return li;
  }));
  if (items.length === 0) e.append(el('li', 'empty', none));
}

// --- trading -----------------------------------------------------------------------------

async function act(work, done) {
  try {
    const outcome = await work();
    if (outcome.accepted === false) say(priceInWords(outcome), true);
    else say(done);
  } catch (e) {
    say(e.message, true);
  }
}

function send(order) {
  const qty = Number($('qty').value);
  if (!Number.isInteger(qty) || qty < 1) { say('Enter a whole number of contracts', true); return; }
  act(() => call('POST', `/sessions/${view.accountId}/orders`, { qty, ...order }), `Sent: ${verb(order.side).toLowerCase()} ${qty} ${order.symbol}`);
}

function sendTicket(side) {
  const i = instrument(symbol), type = $('type').value;
  const order = { symbol, side, type };
  try {
    if (['LIMIT', 'STOP_LIMIT', 'IOC', 'FOK'].includes(type)) order.limit = toTicks(i, $('limit').value, 'a limit price');
    if (['STOP', 'STOP_LIMIT'].includes(type)) order.trigger = toTicks(i, $('trigger').value, 'a stop price');
    if (type === 'TRAILING_STOP') order.trail = toTicks(i, $('trail').value, 'how far to trail');
  } catch (e) {
    say(e.message, true);
    return;
  }
  send(order);
}

function fillPrices() {
  for (const label of document.querySelectorAll('[data-for]')) {
    label.hidden = !label.dataset.for.split(' ').includes($('type').value);
    const input = label.querySelector('input');
    if (label.hidden || input.value || !view) continue;
    const i = instrument(symbol);
    if (input.id === 'trail') input.value = priceText(i, 8);
    else if (i.last !== null || i.bids.length) input.value = priceText(i, i.last ?? i.bids[0].price);
  }
}

async function replay(action) {
  try {
    show(await call('POST', `/sessions/${view.accountId}/replay`, { action, speed }));
  } catch (e) {
    say(e.message, true);
  }
}

// --- start -------------------------------------------------------------------------------

buildLadder();
for (const s of SPEEDS) {
  const b = el('button', '', s + '\u00d7');
  b.dataset.speed = s;
  b.onclick = () => {
    speed = s;
    if (view.state === 'PLAYING') replay('PLAY');
    else draw();
  };
  $('speeds').append(b);
}
$('play').onclick = () => replay(view.state === 'PLAYING' ? 'PAUSE' : 'PLAY');
$('step').onclick = () => replay('STEP');
$('leave').onclick = async () => {
  if (view.state === 'PLAYING' && connected) await replay('PAUSE');
  showLobby();
};
$('type').onchange = fillPrices;
$('ticket').onsubmit = e => e.preventDefault(); // Enter must never send an order: which side would it be?
for (const b of document.querySelectorAll('.sides button')) b.onclick = () => sendTicket(b.dataset.side);
$('flat').onclick = () => act(() => call('POST', `/sessions/${view.accountId}/close-position`, { symbol }), 'Closing: cancels first, then a market order');
fillPrices();

const linked = /^#(\d+)$/.exec(location.hash);
if (linked) call('POST', `/sessions/${linked[1]}/open`).then(enter).catch(showLobby);
else showLobby();
