// Central Insignia Agency: small enhancements. Everything works without this file too.
// No innerHTML anywhere: text is only ever set with textContent. The profile panel is HTML from this server,
// parsed with DOMParser (its scripts never run, and the CSP allows none inline anyway).
'use strict';

document.documentElement.classList.add('js');

// Ask before forms marked with data-confirm, and do not send a form twice.
document.addEventListener('submit', (event) => {
  const form = event.target;
  const question = form.dataset.confirm;
  if (question && !window.confirm(question)) {
    event.preventDefault();
    return;
  }
  if (form.dataset.sent) {
    event.preventDefault();
    return;
  }
  if ((form.method || '').toLowerCase() === 'post') {
    form.dataset.sent = '1';
    form.querySelectorAll('button').forEach((b) => { b.disabled = true; });
  }
});

// Back/forward cache: a page restored after a submit must be usable again.
window.addEventListener('pageshow', () => {
  document.querySelectorAll('form[data-sent]').forEach((form) => {
    delete form.dataset.sent;
    form.querySelectorAll('button').forEach((b) => { b.disabled = false; });
  });
});

// A broken insignia picture becomes its first letter.
document.addEventListener('error', (event) => {
  const img = event.target;
  if (!(img instanceof HTMLImageElement) || !img.classList.contains('icon')) return;
  const span = document.createElement('span');
  span.className = img.className + ' fallback';
  span.textContent = (img.alt || '?').charAt(0);
  span.setAttribute('role', 'img');
  span.setAttribute('aria-label', img.alt);
  img.replaceWith(span);
}, true);

// ---------------------------------------------------------------------------------------------------------------
// People picker: type a name, pick a suggestion, the member id is sent.

let pickerCount = 0;

function initPicker(root) {
  const multi = root.dataset.picker === 'multi';
  const input = root.querySelector('.picker-text');
  const hidden = multi ? null : root.querySelector('input[type=hidden]');
  const chips = root.querySelector('.chips');
  const listId = 'suggest-' + (++pickerCount);

  const list = document.createElement('ul');
  list.className = 'suggest';
  list.id = listId;
  list.hidden = true;
  list.setAttribute('role', 'listbox');
  root.appendChild(list);

  input.setAttribute('role', 'combobox');
  input.setAttribute('aria-autocomplete', 'list');
  input.setAttribute('aria-controls', listId);
  input.setAttribute('aria-expanded', 'false');

  let people = [];
  let active = -1;
  let timer = 0;
  let controller = null;

  const chosenIds = () => multi
    ? Array.from(root.querySelectorAll('input[type=hidden]')).map((i) => i.value)
    : [];

  function close() {
    list.hidden = true;
    list.replaceChildren();
    input.setAttribute('aria-expanded', 'false');
    input.removeAttribute('aria-activedescendant');
    people = [];
    active = -1;
  }

  function note(text) {
    list.replaceChildren();
    const li = document.createElement('li');
    li.className = 'note';
    li.textContent = text;
    list.appendChild(li);
    list.hidden = false;
    input.setAttribute('aria-expanded', 'true');
  }

  function highlight(index) {
    active = index;
    Array.from(list.children).forEach((li, i) => {
      li.setAttribute('aria-selected', String(i === index));
      if (i === index) {
        input.setAttribute('aria-activedescendant', li.id);
        li.scrollIntoView({ block: 'nearest' });
      }
    });
  }

  function avatar(url) {
    if (typeof url !== 'string' || !url.startsWith('https://')) return null;
    const img = document.createElement('img');
    img.className = 'avatar';
    img.alt = '';
    img.referrerPolicy = 'no-referrer';
    img.src = url;
    return img;
  }

  function render(data) {
    const taken = new Set(chosenIds());
    people = (data.people || []).filter((p) => !taken.has(p.id));
    if (people.length === 0) {
      note(data.ready === false
        ? 'The member list is still loading. A member ID works meanwhile.'
        : 'Nobody found.');
      return;
    }
    list.replaceChildren();
    people.forEach((person, i) => {
      const li = document.createElement('li');
      li.id = listId + '-' + i;
      li.setAttribute('role', 'option');
      const img = avatar(person.image);
      if (img) li.appendChild(img);
      const name = document.createElement('span');
      name.className = 'name';
      name.textContent = person.name;
      li.appendChild(name);
      if (person.handle && person.handle !== person.name) {
        const handle = document.createElement('span');
        handle.className = 'handle';
        handle.textContent = '@' + person.handle;
        li.appendChild(handle);
      }
      // mousedown, not click: the input would lose focus and close the list first
      li.addEventListener('mousedown', (e) => { e.preventDefault(); choose(i); });
      list.appendChild(li);
    });
    list.hidden = false;
    input.setAttribute('aria-expanded', 'true');
    highlight(0);
  }

  async function search() {
    const query = input.value.trim();
    if (query.length === 0 || (multi && /[,;\n]/.test(query))) { close(); return; }
    if (controller) controller.abort();
    controller = new AbortController();
    try {
      const response = await fetch('/api/people?q=' + encodeURIComponent(query), {
        signal: controller.signal,
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      });
      if (!response.ok) {
        if (response.status === 401) note('Sign in again to get suggestions.');
        else close();
        return;
      }
      render(await response.json());
    } catch (e) {
      if (e.name !== 'AbortError') close();
    }
  }

  function addChip(person) {
    if (chosenIds().includes(person.id)) return;
    const chip = document.createElement('span');
    chip.className = 'chip';
    const img = avatar(person.image);
    if (img) chip.appendChild(img);
    const name = document.createElement('span');
    name.textContent = person.name;
    chip.appendChild(name);
    const field = document.createElement('input');
    field.type = 'hidden';
    field.name = root.dataset.name;
    field.value = person.id;
    chip.appendChild(field);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.textContent = '×';
    remove.setAttribute('aria-label', 'Remove ' + person.name);
    remove.addEventListener('click', () => { chip.remove(); input.focus(); });
    chip.appendChild(remove);
    chips.appendChild(chip);
  }

  function choose(index) {
    const person = people[index];
    if (!person) return;
    if (multi) {
      addChip(person);
      input.value = '';
    } else {
      hidden.value = person.id;
      input.value = person.name;
      root.classList.add('picked');
    }
    close();
    input.focus();
  }

  input.addEventListener('input', () => {
    if (hidden) { hidden.value = ''; root.classList.remove('picked'); }
    window.clearTimeout(timer);
    timer = window.setTimeout(search, 150);
  });

  input.addEventListener('keydown', (e) => {
    const open = !list.hidden && people.length > 0;
    if (e.key === 'ArrowDown' && open) { e.preventDefault(); highlight((active + 1) % people.length); }
    else if (e.key === 'ArrowUp' && open) { e.preventDefault(); highlight((active - 1 + people.length) % people.length); }
    else if (e.key === 'Enter' && open && active >= 0) { e.preventDefault(); choose(active); }
    else if (e.key === 'Escape' && !list.hidden) { e.preventDefault(); close(); }
    else if (e.key === 'Backspace' && multi && input.value === '' && chips.lastElementChild) { chips.lastElementChild.remove(); }
  });

  input.addEventListener('blur', () => window.setTimeout(close, 120));

  // a multi picker counts as filled when it has chips
  if (multi) {
    const form = root.closest('form');
    if (form) form.addEventListener('submit', (e) => {
      if (chosenIds().length === 0 && input.value.trim() === '') {
        e.preventDefault();
        e.stopImmediatePropagation();
        input.setCustomValidity('Choose at least one person.');
        input.reportValidity();
        input.addEventListener('input', () => input.setCustomValidity(''), { once: true });
      }
    }, true);
  }
}

// ---------------------------------------------------------------------------------------------------------------
// Insignia form: show only the fields that matter for the chosen transfer, and fill in presets.

function initInsigniaForm(form) {
  const transfer = form.querySelector('[data-transfer]');
  if (!transfer) return;
  const hint = form.querySelector('[data-transfer-hint]');
  const max = form.querySelector('[name=maxCharges]');

  function update() {
    const bestow = transfer.value === 'BESTOW';
    form.querySelectorAll('[data-bestow-only]').forEach((el) => { el.hidden = !bestow; });
    if (max) {
      max.min = bestow ? '1' : '0';
      if (bestow && Number(max.value) < 1) max.value = '3';
    }
    const option = transfer.selectedOptions[0];
    if (hint && option) hint.textContent = option.dataset.explanation || '';
  }

  transfer.addEventListener('change', update);

  form.querySelectorAll('[data-preset-transfer]').forEach((button) => {
    button.addEventListener('click', () => {
      transfer.value = button.dataset.presetTransfer;
      if (max) max.value = button.dataset.presetMax;
      const set = (name, value) => {
        const box = form.querySelector('input[type=checkbox][name=' + name + ']');
        if (box) box.checked = value === 'true';
      };
      set('hideable', button.dataset.presetHideable);
      set('chargesPublic', button.dataset.presetPublic);
      set('stackable', button.dataset.presetStackable);
      update();
    });
  });

  update();
}

// Issue form: the charges field only for insignia that can be bestowed.
function initIssueForm(form) {
  const select = form.querySelector('select[name=insignia]');
  const charges = form.querySelector('[name=charges]');
  if (!select || !charges) return;

  function update() {
    const option = select.selectedOptions[0];
    const max = option ? option.dataset.maxCharges : undefined;
    form.querySelectorAll('[data-charges]').forEach((el) => { el.hidden = !max; });
    charges.disabled = !max;
    if (max) {
      charges.max = max;
      charges.placeholder = max;
    }
  }

  select.addEventListener('change', update);
  update();
}

document.querySelectorAll('[data-picker]').forEach(initPicker);
document.querySelectorAll('form').forEach(initInsigniaForm);
document.querySelectorAll('form.issue-form').forEach(initIssueForm);

// ---------------------------------------------------------------------------------------------------------------
// Popovers made of <details> (account menu, new insignia modal): close on Escape and on a click outside.

function closeDetails(details) {
  if (!details.open) return;
  details.open = false;
  const summary = details.querySelector('summary');
  if (summary) summary.focus();
}

document.addEventListener('keydown', (e) => {
  if (e.key !== 'Escape') return;
  // a picker's suggestion list closes first, on its own
  if (document.activeElement && document.activeElement.getAttribute('aria-expanded') === 'true') return;
  if (document.body.classList.contains('panel-open')) { closePanel(); return; }
  document.querySelectorAll('details.menu[open], details.new-insignia[open]').forEach(closeDetails);
});

document.addEventListener('click', (e) => {
  document.querySelectorAll('details.menu[open]').forEach((menu) => {
    if (!menu.contains(e.target)) menu.open = false;
  });
  const modal = e.target instanceof Element ? e.target.closest('details.new-insignia') : null;
  if (modal && (e.target.classList.contains('modal') || e.target.closest('.modal-x'))) {
    e.preventDefault();
    closeDetails(modal);
  }
});

// Opening the modal puts the cursor in its first field.
document.querySelectorAll('details.new-insignia').forEach((details) => {
  details.addEventListener('toggle', () => {
    if (details.open) {
      const first = details.querySelector('.modal input:not([type=hidden]), .modal textarea');
      if (first) first.focus();
    }
  });
});

// ---------------------------------------------------------------------------------------------------------------
// Profile panel: a click on a person opens their profile next to the page (a sheet on phones). Without this
// script the same links open /people/<id> as a page.

let panel = null;
let panelOpener = null;
let panelRequest = null;

function ensurePanel() {
  if (panel) return panel;
  const shell = document.querySelector('.shell');
  if (!shell) return null;
  const backdrop = document.createElement('div');
  backdrop.className = 'flexpane-backdrop';
  backdrop.addEventListener('click', () => closePanel());
  panel = document.createElement('aside');
  panel.className = 'flexpane';
  panel.setAttribute('role', 'dialog');
  panel.setAttribute('aria-label', 'Profile');
  panel.tabIndex = -1;
  shell.append(backdrop, panel);
  return panel;
}

function loadingPanel() {
  const inner = document.createElement('div');
  inner.className = 'flexpane-inner loading';
  const head = document.createElement('div');
  head.className = 'flexpane-head';
  const title = document.createElement('h2');
  title.textContent = 'Profile';
  head.appendChild(title);
  const body = document.createElement('div');
  body.className = 'flexpane-body';
  ['skel-photo', 'skel-line wide', 'skel-line', 'skel-line short'].forEach((c) => {
    const s = document.createElement('div');
    s.className = 'skel ' + c;
    body.appendChild(s);
  });
  inner.append(head, body);
  return inner;
}

async function openProfile(id, opener, href) {
  const target = ensurePanel();
  if (!target) { window.location.href = href; return; }
  panelOpener = opener;
  if (panelRequest) panelRequest.abort();
  panelRequest = new AbortController();
  target.replaceChildren(loadingPanel());
  // an entry in the history, so the back button (or swipe) closes the panel, like on a phone it should
  if (!(history.state && history.state.panel)) history.pushState({ panel: id }, '');
  document.body.classList.add('panel-open');
  document.querySelectorAll('[data-profile].selected').forEach((el) => el.classList.remove('selected'));
  try {
    const response = await fetch('/people/' + encodeURIComponent(id) + '?panel=1', {
      signal: panelRequest.signal, credentials: 'same-origin', headers: { Accept: 'text/html' },
    });
    if (!response.ok) { window.location.href = href; return; }
    const doc = new DOMParser().parseFromString(await response.text(), 'text/html');
    target.replaceChildren(...Array.from(doc.body.childNodes).map((n) => document.adoptNode(n)));
    target.dataset.person = id;
    tickTimes();
    const close = target.querySelector('[data-close-panel]');
    if (close) close.focus();
  } catch (e) {
    if (e.name !== 'AbortError') window.location.href = href;
  }
}

function closePanel(fromHistory) {
  if (!panel) return;
  if (!fromHistory && history.state && history.state.panel) { history.back(); return; }
  document.body.classList.remove('panel-open');
  if (panelRequest) panelRequest.abort();
  window.setTimeout(() => { if (!document.body.classList.contains('panel-open')) panel.replaceChildren(); }, 250);
  if (panelOpener && document.contains(panelOpener)) panelOpener.focus();
  panelOpener = null;
}

window.addEventListener('popstate', () => {
  if (document.body.classList.contains('panel-open')) closePanel(true);
});

document.addEventListener('click', (e) => {
  if (!(e.target instanceof Element)) return;
  if (e.target.closest('[data-close-panel]')) { closePanel(); return; }
  const link = e.target.closest('a[data-profile]');
  if (!link || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) return;
  e.preventDefault();
  const menu = link.closest('details.menu');
  if (menu) menu.open = false;
  openProfile(link.dataset.profile, link, link.href);
});

// Copy buttons (member id) with a short confirmation.
let toastTimer = 0;
function toast(text) {
  let el = document.querySelector('.toast');
  if (!el) {
    el = document.createElement('div');
    el.className = 'toast';
    el.setAttribute('role', 'status');
    document.body.appendChild(el);
  }
  el.textContent = text;
  el.classList.add('show');
  window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => el.classList.remove('show'), 1800);
}

document.addEventListener('click', async (e) => {
  const button = e.target instanceof Element ? e.target.closest('[data-copy]') : null;
  if (!button) return;
  try {
    await navigator.clipboard.writeText(button.dataset.copy);
    toast(button.dataset.copied || 'Copied');
  } catch (_) {
    toast(button.dataset.copy);
  }
});

// Local times in profiles keep ticking.
function tickTimes() {
  document.querySelectorAll('.local-time[data-tz]').forEach((el) => {
    try {
      el.textContent = new Intl.DateTimeFormat('en-US', { timeZone: el.dataset.tz, hour: 'numeric', minute: '2-digit' }).format(new Date());
    } catch (_) { /* unknown zone: keep what the server wrote */ }
  });
}
window.setInterval(tickTimes, 30000);
