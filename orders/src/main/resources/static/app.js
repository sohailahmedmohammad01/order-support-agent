const $ = (id) => document.getElementById(id);
let token = null; // Kept in memory only, so it is gone when the page closes.
let conversation = null;
let timer = null;

async function call(path, body) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const response = await fetch(path, body ? { method: 'POST', headers, body: JSON.stringify(body) } : { headers });
  if (!response.ok) throw Object.assign(new Error(), { status: response.status });
  return response.json();
}

function make(tag, className, text) {
  const element = document.createElement(tag);
  element.className = className;
  element.textContent = text; // Never innerHTML: messages are not trusted markup.
  return element;
}

function signOut(message = '') {
  clearInterval(timer);
  token = null;
  $('login').hidden = false;
  $('bar').hidden = $('chat').hidden = $('desk').hidden = true;
  $('password').value = '';
  $('message').textContent = message;
  newChat();
}

function problem(error, text) {
  if (error.status === 401) signOut('Your session ended. Sign in again.');
  else $('message').textContent = text;
}

// Customer

function newChat() {
  clearInterval(timer);
  conversation = null;
  $('lines').replaceChildren();
  setWaiting(false);
}

function setWaiting(waiting) {
  $('text').disabled = waiting;
  $('send').querySelector('button').disabled = waiting;
}

function showChat(chat) {
  conversation = chat.conversation;
  $('lines').replaceChildren(...chat.lines.map((line) => make('li', line.from, line.text)));
  setWaiting(chat.waiting);
  clearInterval(timer);
  if (chat.waiting) timer = setInterval(checkDecision, 4000);
}

async function checkDecision() {
  const open = conversation;
  try {
    const chat = await call(`/api/chat/${open}`);
    if (open === conversation && !chat.waiting) showChat(chat);
  } catch (error) {
    if (error.status === 401) signOut('Your session ended. Sign in again.');
  }
}

$('send').addEventListener('submit', async (event) => {
  event.preventDefault();
  const text = $('text').value.trim();
  if (!text) return;
  $('message').textContent = '';
  setWaiting(true);
  const mine = make('li', 'customer', text);
  const busy = make('li', 'busy', 'Working on it…');
  $('lines').append(mine, busy);
  const user = token;
  const open = conversation;
  try {
    const chat = await call('/api/chat', { conversation, message: text });
    if (user !== token || open !== conversation) return; // Signed out or started a new chat meanwhile.
    $('text').value = '';
    showChat(chat);
    if (!chat.waiting) $('text').focus();
  } catch (error) {
    if (user !== token) return;
    mine.remove();
    busy.remove();
    setWaiting(false);
    problem(error, 'The assistant did not answer. Check that the agent and the model are running, then try again.');
  }
});

// Support lead

function refundCard(refund) {
  const item = make('li', '', '');
  item.append(
    make('strong', '', `${refund.itemName}, $${refund.amount.toFixed(2)}`),
    make('p', 'meta', `Request ${refund.id}. ${refund.customer}, order ${refund.orderId}. Reason chosen by the AI: ${refund.reason.toLowerCase().replace('_', ' ')}.`),
  );
  if (refund.status === 'WAITING') {
    const actions = make('div', 'actions', '');
    const approve = make('button', '', 'Approve and pay');
    const reject = make('button', 'quiet', 'Reject');
    approve.onclick = () => decide(refund.id, true, actions);
    reject.onclick = () => decide(refund.id, false, actions);
    actions.append(approve, reject);
    item.append(make('p', 'meta', 'What the customer wrote:'), make('blockquote', '', refund.customerMessage), actions);
  } else {
    item.append(make('p', 'meta', `${refund.status === 'PAID' ? 'Approved and paid' : 'Rejected'} by ${refund.decidedBy}.`));
  }
  return item;
}

async function decide(id, approve, actions) {
  actions.querySelectorAll('button').forEach((button) => { button.disabled = true; });
  $('message').textContent = '';
  try {
    await call(`/api/refunds/${id}/decision`, { approve });
  } catch (error) {
    problem(error, error.status === 409 ? 'Someone already decided this refund.' : 'The decision was not saved. Try again.');
  }
  if (token) await showDesk();
}

let shown = '';
async function showDesk() {
  try {
    const [refunds, activity] = await Promise.all([call('/api/refunds'), call('/api/activity')]);
    const next = JSON.stringify([refunds, activity]);
    if (next === shown && $('waiting').children.length) return; // Nothing new, so keep the keyboard focus.
    shown = next;
    const fill = (id, items, empty) => $(id).replaceChildren(...(items.length ? items : [make('li', 'empty', empty)]));
    fill('waiting', refunds.filter((r) => r.status === 'WAITING').map(refundCard), 'Nothing is waiting.');
    fill('decided', refunds.filter((r) => r.status !== 'WAITING').map(refundCard), 'Nothing yet.');
    fill('activity', activity.map((a) => make('li', '', `${a.at.slice(0, 19).replace('T', ' ')}  ${a.who}  ${a.action}  ${a.detail}`)), 'Nothing yet.');
  } catch (error) {
    problem(error, 'The list could not be loaded.');
  }
}

$('login').addEventListener('submit', async (event) => {
  event.preventDefault();
  $('message').textContent = '';
  try {
    const result = await call('/api/login', { username: $('username').value, password: $('password').value });
    token = result.token;
    const lead = result.role === 'lead'; // Only for show. The service enforces it.
    $('who').textContent = $('username').selectedOptions[0].text;
    $('login').hidden = true;
    $('bar').hidden = false;
    $('new-chat').hidden = $('chat').hidden = lead;
    $('desk').hidden = !lead;
    if (lead) {
      shown = '';
      await showDesk();
      timer = setInterval(showDesk, 4000);
    } else {
      $('text').focus();
    }
  } catch (error) {
    token = null;
    $('message').textContent = error.status === 401
      ? 'Wrong password. It is DEMO_PASSWORD in your .env file.'
      : 'Sign-in is not working. Check that the order service is running.';
  }
});

$('new-chat').addEventListener('click', () => { newChat(); $('text').focus(); });
$('logout').addEventListener('click', () => signOut());
