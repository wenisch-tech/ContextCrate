import Alpine from 'alpinejs';
import { knowledgeGraph } from './knowledge-graph.js';
import { createIcons, X, Menu, LayoutDashboard, Network, Files, ScanSearch, Activity,
  Settings2, KeyRound, Boxes, Shield, ArrowLeftRight, UserRound, LockKeyhole, Braces,
  LogOut, Plus, Search, ArrowLeft, ArrowRight, Sun, Moon, Bug, BookOpen, UsersRound, MessageSquare, Gauge, Waypoints, ZoomIn, ZoomOut, Maximize2, RefreshCw, Play, Pause, Globe, GitBranch, Database, Cloud, Brain,
  FileText, FileType, FileSpreadsheet, Presentation, Hash, LetterText, FileCode, Image, File, Repeat, CalendarDays, SlidersHorizontal } from 'lucide';

const icons = { Globe, GitBranch, Database, Cloud, Brain, X, Menu, LayoutDashboard, Network, Files, ScanSearch, Activity, Settings2,
  KeyRound, Boxes, Shield, ArrowLeftRight, UserRound, LockKeyhole, Braces, LogOut, Plus,
  Search, ArrowLeft, ArrowRight, Sun, Moon, Bug, BookOpen, UsersRound, MessageSquare, Gauge, Waypoints,
  ZoomIn, ZoomOut, Maximize2, RefreshCw, Play, Pause,
  FileText, FileType, FileSpreadsheet, Presentation, Hash, LetterText, FileCode, Image, File, Repeat, CalendarDays, SlidersHorizontal };

// lucide 1.x ships no brand icons; this is the GitHub mark it provided up to 0.x.
const Github = [
  ['path', { d: 'M15 22v-4a4.8 4.8 0 0 0-1-3.5c3 0 6-2 6-5.5.08-1.25-.27-2.48-1-3.5.28-1.15.28-2.35 0-3.5 0 0-1 0-3 1.5-2.64-.5-5.36-.5-8 0C6 2 5 2 5 2c-.3 1.15-.3 2.35 0 3.5A5.403 5.403 0 0 0 4 9c0 3.5 3 5.5 6 5.5-.39.49-.68 1.05-.85 1.65-.17.6-.22 1.23-.15 1.85v4' }],
  ['path', { d: 'M9 18c-4.51 2-5-2-7-2' }]
];
icons.Github = Github;

const storedTheme = (() => {
  try { return localStorage.getItem('contextcrate-theme'); } catch { return null; }
})();
const preferredTheme = storedTheme || (matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark');
const applyTheme = mode => {
  document.documentElement.dataset.theme = mode;
  document.documentElement.classList.toggle('light', mode === 'light');
};
applyTheme(preferredTheme);

const csrf = () => {
  const token = document.querySelector('meta[name="_csrf"]');
  const header = document.querySelector('meta[name="_csrf_header"]');
  return token && header ? { [header.content]: token.content } : {};
};

Alpine.store('shell', {
  sidebar: false,
  toggle() { this.sidebar = !this.sidebar; },
  close() { this.sidebar = false; }
});

Alpine.store('theme', {
  mode: preferredTheme,
  toggle() {
    this.mode = this.mode === 'dark' ? 'light' : 'dark';
    applyTheme(this.mode);
    try { localStorage.setItem('contextcrate-theme', this.mode); } catch { /* use the current page only */ }
  }
});

Alpine.data('knowledgeGraph', knowledgeGraph);
// Memory > Structure: the types of a memory crate and their fields, saved as one document.
Alpine.data('memoryStructure', () => ({
  types: [],
  usage: { records: {}, facts: {} },
  editable: false,
  next: 0,
  init() {
    this.usage = JSON.parse(this.$root.dataset.usage);
    this.editable = !!this.$root.querySelector('form[data-owner]');
    this.types = JSON.parse(this.$root.dataset.types).map((type) => this.keyed(type));
  },
  keyed(type) {
    return { ...type, id: this.next++, fields: type.fields.map((field) => ({ ...field, id: this.next++ })) };
  },
  records(type) { return this.usage.records[type.type] || 0; },
  facts(type, field) { return this.usage.facts[`${type.type}.${field.field}`] || 0; },
  addType() { this.types.push(this.keyed({ type: '', label: '', hint: '', fields: [] })); },
  removeType(index) {
    const count = this.records(this.types[index]);
    if (!count || window.confirm(`Records of this type that become Other: ${count}. Remove it?`)) this.types.splice(index, 1);
  },
  addField(type) { type.fields.push({ id: this.next++, field: '', label: '', policy: 'replace' }); },
  removeField(type, index) {
    const count = this.facts(type, type.fields[index]);
    if (!count || window.confirm(`Facts that become plain sentences: ${count}. Remove the field?`)) type.fields.splice(index, 1);
  },
  move(type, index, step) {
    const [field] = type.fields.splice(index, 1);
    type.fields.splice(index + step, 0, field);
  },
  json() {
    return JSON.stringify(this.types.map(({ id, fields, ...type }) => ({
      ...type,
      fields: fields.map(({ id: _, ...field }) => field),
    })));
  },
}));

// Ingestion job: one step at a time, with a summary before saving. The fields are ordinary form fields.
const SCHEDULES = { '0 * * * *': 'Every hour', '0 7 * * *': 'Every day at 07:00', '0 7 * * 1': 'Mondays at 07:00' };
Alpine.data('jobWizard', () => ({
  step: 'basics', furthest: 0, steps: [], edit: false, saving: false,
  preset: '0 7 * * *', cron: '0 7 * * *', auth: 'NONE', semantic: false, method: 'percentile', robots: true,
  bytes: {}, typesOn: 0, typesAll: 0, summary: [],
  init() {
    const data = this.$root.dataset;
    this.edit = data.edit === 'true';
    this.steps = data.files === 'true' ? ['basics', 'types', 'scope', 'schedule', 'processing', 'review']
      : ['basics', 'scope', 'signin', 'schedule', 'processing', 'review'];
    if (this.edit) this.furthest = this.steps.length - 1;
    this.cron = data.cron;
    this.preset = data.mode === 'MANUAL' ? 'manual' : (SCHEDULES[data.cron] ? data.cron : 'custom');
    this.auth = data.auth; this.semantic = data.semantic === 'true'; this.method = data.method; this.robots = data.robots === 'true';
    this.$nextTick(() => this.countTypes());
    // The browser's Back button goes one step back instead of leaving the page and losing the input.
    history.replaceState({ step: 'basics' }, '');
    window.addEventListener('popstate', event => { if (this.steps.includes(event.state?.step)) this.show(event.state.step); });
  },
  show(step) {
    if (step === 'review') this.summary = this.summarise();
    this.step = step;
    this.furthest = Math.max(this.furthest, this.steps.indexOf(step));
    this.$nextTick(() => { this.$root.querySelector(`#step-${step}`)?.focus({ preventScroll: true }); window.scrollTo({ top: 0 }); });
  },
  go(step) {
    // Jumping ahead has to pass the same checks as Continue.
    if (step === this.step || (this.steps.indexOf(step) > this.steps.indexOf(this.step) && !this.valid(this.step))) return;
    history.pushState({ step }, ''); this.show(step);
  },
  back() { this.go(this.steps[Math.max(0, this.steps.indexOf(this.step) - 1)]); },
  reached(step) { return this.steps.indexOf(step) <= this.furthest; },
  stateOf(step) { return this.step === step ? 'is-now' : (this.steps.indexOf(step) < this.furthest ? 'is-done' : ''); },
  // Whether the fields of a step are filled in correctly; the first that is not gets the browser's message.
  valid(step) {
    const invalid = [...this.$root.querySelectorAll(`[data-step="${step}"] :is(input, select, textarea)`)].find(field => !field.checkValidity());
    if (!invalid) return true;
    const show = () => this.$nextTick(() => { const more = invalid.closest('details'); if (more) more.open = true; invalid.reportValidity(); });
    if (step !== this.step) { history.pushState({ step }, ''); this.show(step); this.$nextTick(show); } else show();
    return false;
  },
  blocker() {
    return this.typesAll && !this.typesOn && ['types', 'review'].includes(this.step) ? 'Switch on at least one file type.' : '';
  },
  advance() {
    if (this.blocker() || !this.valid(this.step)) return;
    if (this.step !== 'review') { this.go(this.steps[this.steps.indexOf(this.step) + 1]); return; }
    this.save();
  },
  save() {
    if (this.saving || !this.steps.every(step => this.valid(step))) return;
    this.saving = true;
    this.$root.querySelector('form').submit();
  },
  pick() { if (this.preset !== 'manual' && this.preset !== 'custom') this.cron = this.preset; },
  types() { return [...this.$root.querySelectorAll('.ov-types input[type="checkbox"]:enabled')]; },
  countTypes() { const all = this.types(); this.typesAll = all.length; this.typesOn = all.filter(box => box.checked).length; },
  setTypes(on) { this.types().forEach(box => { box.checked = on; }); this.countTypes(); },
  size(value) {
    const bytes = Number(value);
    if (!(bytes > 0)) return 'Enter a number of bytes';
    const unit = bytes >= 1048576 ? [1048576, 'MB'] : [1024, 'KB'];
    return `About ${Math.round(bytes / unit[0] * 10) / 10} ${unit[1]}`;
  },
  summarise() {
    const form = this.$root.querySelector('form');
    const value = name => form.elements.namedItem(name)?.value?.trim() || '';
    const rows = [{ label: 'Name', value: value('name'), step: 'basics' }];
    const add = (label, text, step) => { if (text) rows.push({ label, value: text, step }); };
    if (this.typesAll) {
      add('Start', value('ref') && `Branch, tag or commit ${value('ref')}`, 'basics');
      const off = this.types().filter(box => !box.checked).map(box => box.dataset.label);
      add('File types', off.length ? `All supported except ${off.join(', ')}` : 'All supported types', 'types');
      add('Paths', value('includePatterns') + (value('excludePatterns') ? `, skipping ${value('excludePatterns')}` : ''), 'scope');
      add('Limits', `Up to ${value('maxFiles')} files. Largest file: ${this.size(value('maxFileBytes')).toLowerCase()}`, 'scope');
    } else {
      add('Start address', value('seedUrl'), 'basics');
      add('Hosts', value('allowedHost') || 'The host of the start address', 'basics');
      add('Reach', `${value('maxDepth')} links deep, up to ${value('maxPages')} pages`, 'scope');
      add('Only', value('includeUrlPatterns'), 'scope');
      add('Skipped', value('excludeUrlPatterns'), 'scope');
      add('Login', { NONE: 'None', FORM: 'Login form', OAUTH2: 'Keycloak / OAuth2' }[this.auth], 'signin');
    }
    add('Schedule', this.preset === 'manual' ? 'Manual' : SCHEDULES[this.cron] || `Cron ${this.cron}`, 'schedule');
    add('Chunks', `Up to ${value('chunkSize')} characters, ${value('chunkOverlap')} overlap${this.semantic ? ', cut where the topic changes' : ''}`, 'processing');
    return rows;
  }
}));

// Folder browser of a Nextcloud source. The chosen path goes into a plain text field, so it can be typed too.
Alpine.data('nextcloudFolders', () => ({
  open: false,
  current: '',
  folders: [],
  message: '',
  request: 0,
  get crumbs() {
    const parts = this.current ? this.current.split('/') : [];
    return parts.map((name, i) => ({ name, path: parts.slice(0, i + 1).join('/') }));
  },
  field(name) { return this.$root.querySelector(`[name="${name}"]`); },
  reset() { this.request++; this.open = false; this.message = ''; },
  browse() { this.show(this.field('ncFolder').value.trim()); },
  choose() { this.field('ncFolder').value = this.current; this.open = false; },
  async show(folder) {
    const { endpoint, sourceId } = this.$root.dataset;
    const body = new URLSearchParams({
      _csrf: this.$root.closest('form').querySelector('input[name="_csrf"]').value,
      url: this.field('ncUrl').value,
      username: this.field('ncUsername').value,
      password: this.field('ncPassword').value,
      trustAllCertificates: this.field('ncTrustAll').checked,
      folder
    });
    if (sourceId) body.set('sourceId', sourceId);
    const request = ++this.request;
    this.message = 'Loading folders…';
    try {
      const response = await fetch(endpoint, { method: 'POST', body, headers: { Accept: 'application/json' } });
      const result = await response.json();
      if (request !== this.request) return;
      if (!response.ok) throw new Error(result.error || 'Folders could not be loaded');
      this.current = result.folder;
      this.folders = result.folders;
      this.open = true;
      this.message = '';
    } catch (error) {
      if (request !== this.request) return;
      this.open = false;
      // A response that is not JSON is a sign-in page or a refusal; its parse error helps nobody.
      this.message = error instanceof SyntaxError ? 'Folders could not be loaded' : error.message;
    }
  }
}));

Alpine.data('liveView', (crateId, runId = '') => ({
  state: null,
  connection: 'connecting',
  source: null,
  pollTimer: null,
  retryTimer: null,
  init() {
    this.connect();
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && this.connection !== 'live') this.startPolling();
    });
  },
  get query() { return runId ? `?runId=${encodeURIComponent(runId)}` : ''; },
  connect() {
    this.connection = 'connecting';
    this.source?.close();
    this.source = new EventSource(`/api/v1/crates/${crateId}/live${this.query}`);
    this.source.addEventListener('snapshot', event => {
      this.state = JSON.parse(event.data);
      this.connection = 'live';
      this.stopPolling();
    });
    this.source.onerror = () => {
      this.source?.close();
      this.connection = 'stale';
      this.startPolling();
      clearTimeout(this.retryTimer);
      this.retryTimer = setTimeout(() => this.connect(), 30000);
    };
  },
  async refresh() {
    if (document.hidden) return;
    try {
      const response = await fetch(`/api/v1/crates/${crateId}/live/snapshot${this.query}`, { headers: { Accept: 'application/json' } });
      if (!response.ok) throw new Error();
      this.state = await response.json();
      this.connection = 'polling';
    } catch { this.connection = 'offline'; }
  },
  startPolling() {
    if (this.pollTimer) return;
    this.refresh();
    this.pollTimer = setInterval(() => this.refresh(), 5000);
  },
  stopPolling() { clearInterval(this.pollTimer); this.pollTimer = null; }
}));

// The server renders instants in ISO form; show them in the reader's locale and time zone.
function formatTimes(root = document) {
  root.querySelectorAll('time[datetime]').forEach(element => {
    const value = new Date(element.dateTime);
    if (!Number.isNaN(value.getTime())) element.textContent = value.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
  });
}

// A unified diff arrives as one escaped text; wrap its lines so additions and removals can be coloured.
function colourDiff() {
  document.querySelectorAll('[data-diff] code').forEach(code => {
    const lines = code.textContent.split('\n').map(line => {
      const span = document.createElement('span');
      span.textContent = line || ' ';
      if (line.startsWith('+') && !line.startsWith('+++')) span.className = 'is-added';
      else if (line.startsWith('-') && !line.startsWith('---')) span.className = 'is-removed';
      else if (line.startsWith('@@')) span.className = 'is-hunk';
      return span;
    });
    code.replaceChildren(...lines);
  });
}

// The status line, sources and quality of the Overview are rendered by the server. When the live
// numbers show that something changed, fetch the page again and swap those regions.
Alpine.data('overviewRefresh', () => ({
  seen: null, timer: null,
  watch(state) {
    if (!state) return;
    const run = state.run;
    const now = JSON.stringify([state.metrics, state.indexHealth.healthy, state.runs.map(item => item.status),
      run && [run.summary.status, run.discovered, run.fetched, run.failed, run.work.map(item => item.status)]]);
    if (this.seen === null || this.seen === now) { this.seen = now; return; }
    this.seen = now;
    // Throttled rather than debounced, so a busy run cannot keep postponing the update.
    this.timer ??= setTimeout(() => { this.timer = null; this.reload(); }, 1500);
  },
  async reload() {
    const response = await fetch(location.href, { headers: { Accept: 'text/html' } }).catch(() => null);
    if (!response?.ok) return;
    const page = new DOMParser().parseFromString(await response.text(), 'text/html');
    this.$root.querySelectorAll('[data-refresh]').forEach(region => {
      const next = page.querySelector(`[data-refresh="${region.dataset.refresh}"]`);
      if (!next) return;
      const open = [...region.querySelectorAll('details')].map(item => item.open);
      region.innerHTML = next.innerHTML;
      region.querySelectorAll('details').forEach((item, i) => { item.open = open[i] ?? item.open; });
    });
    createIcons({ icons });
    formatTimes(this.$root);
  }
}));

// A text to copy that names this server. The page is rendered with the address the server believes it has, which behind a
// proxy may not be the one in the visitor's address bar; the marked element gets that one.
Alpine.data('address', () => ({
  copied: false,
  target() { return this.$root.querySelector('[data-origin]') ?? this.$root; },
  init() {
    const target = this.target();
    const server = target.dataset.origin;
    if (server && server !== location.origin) target.textContent = target.textContent.split(server).join(location.origin);
  },
  async copy() {
    try {
      await navigator.clipboard.writeText(this.target().textContent);
      this.copied = true;
      setTimeout(() => { this.copied = false; }, 2000);
    } catch {
      getSelection().selectAllChildren(this.target()); // no clipboard without HTTPS: leave it selected
    }
  }
}));

Alpine.data('providerFields', (embedding, reranking, strategy) => ({
  embedding, reranking, strategy
}));

// Local model download in the crate settings: nothing is fetched before the owner confirms, and it runs on the server.
Alpine.data('modelDownload', () => ({
  installed: false, running: false, confirming: false, question: '', message: '',
  init() {
    this.installed = this.$root.dataset.installed === 'true';
    this.poll();
  },
  field(name) { return document.getElementById(`${this.$root.dataset.fields}-${name}`); },
  status() {
    if (this.message) return this.message;
    if (this.running) return 'Downloading in the background. You can leave this page.';
    if (this.installed) return 'The model is on this server.';
    return 'Not downloaded. Until it is, search and chat match words only. Nothing is fetched unless you confirm it.';
  },
  ask() {
    this.message = '';
    if (document.querySelector(this.$root.dataset.provider).value !== 'local') { this.message = 'Select the local provider first.'; return; }
    const changed = ['model-id', 'revision', 'download-url', 'cache-path', 'model-path'].some(name => this.field(name) && this.field(name).value !== this.field(name).defaultValue);
    // A model that is already here, or an offline bundle, needs no network and no question.
    if ((this.installed && !changed) || this.field('model-path')?.value.trim()) { this.run(); return; }
    const url = this.field('download-url')?.value.trim();
    if (!url) { this.message = 'Enter a download URL, or an offline bundle path.'; return; }
    this.question = `Download ${this.field('model-id').value.trim()} from ${url}? The server needs access to that address and stores the files in ${this.field('cache-path').value.trim()}. The provider settings on this page are saved first.`;
    this.confirming = true;
  },
  async run() {
    this.confirming = false; this.running = true; this.message = '';
    try {
      const form = this.$root.closest('form');
      const saved = await fetch(this.$root.dataset.base, { method: 'POST', body: new FormData(form) });
      if (!saved.ok) throw new Error('The provider settings could not be saved.');
      const token = form.querySelector('input[name="_csrf"]');
      const started = await fetch(this.$root.dataset.base + this.$root.dataset.path, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' }, body: new URLSearchParams(token ? { [token.name]: token.value } : {}) });
      const result = await started.json();
      if (!started.ok) throw new Error(result.error || 'The download could not be started.');
      this.apply(result);
    } catch (error) { this.running = false; this.message = error.message; }
  },
  async poll() {
    try {
      const response = await fetch(this.$root.dataset.base + this.$root.dataset.path, { headers: { Accept: 'application/json' } });
      if (response.ok) this.apply(await response.json());
    } catch { if (this.running) setTimeout(() => this.poll(), 5000); }
  },
  apply(result) {
    this.installed = result.installed;
    this.running = result.state === 'RUNNING';
    if (this.running) { setTimeout(() => this.poll(), 2000); return; }
    if (result.state === 'FAILED') this.message = result.message;
    if (result.state === 'READY') this.message = this.$root.dataset.rebuild === 'true'
      ? 'The model is ready. This crate’s index is being rebuilt so its documents can be searched by meaning.'
      : 'The model is ready.';
  }
}));
Alpine.data('asyncAction', () => ({
  busy: false, message: '', error: false,
  async post(url, form = null) {
    this.busy = true; this.error = false; this.message = 'Working…';
    try {
      const response = await fetch(url, { method: 'POST', headers: csrf(), body: form ? new FormData(form) : undefined });
      const result = await response.json();
      if (!response.ok) throw new Error(result.error || 'The operation failed.');
      this.message = result.status || 'Complete.';
    } catch (error) { this.error = true; this.message = error.message; }
    finally { this.busy = false; }
  }
}));


// The crate form: name and description, and, when the administrator allows it, a dedicated S3 storage
// and/or search backend with a connection test for each. Talks to the REST API with the session cookie.
const SEARCH_BACKENDS = {
  opensearch: { label: 'OpenSearch', endpoint: 'https://opensearch.example.com:9200', hint: 'Base URL of the cluster.', auth: 'basic', prefixHint: 'Index names start with this prefix.' },
  elasticsearch: { label: 'Elasticsearch', endpoint: 'https://elasticsearch.example.com:9200', hint: 'Base URL of the cluster (Elasticsearch 8 or newer).', auth: 'key-or-basic', prefixHint: 'Index names start with this prefix.' },
  qdrant: { label: 'Qdrant', endpoint: 'https://qdrant.example.com:6333', hint: 'Base URL of the REST API (Qdrant 1.10 or newer).', auth: 'key', prefixHint: 'Collection names start with this prefix.' },
  pgvector: { label: 'PostgreSQL with pgvector', endpoint: 'jdbc:postgresql://db.example.com:5432/contextcrate', hint: 'JDBC URL of a database that has the pgvector extension.', auth: 'basic', prefixHint: 'Lowercase letters, digits and underscores, up to 20 characters.' }
};

// Used by the creation wizard; the administrator's "Duplicate crate" dialog is the same form with another target.
const crateForm = (config = {}) => ({
  allowStorage: !!config.allowStorage, allowSearch: !!config.allowSearch, allowUnsafe: !!config.allowUnsafe, globalTrust: !!config.globalTrust, searchBackends: SEARCH_BACKENDS,
  // A role can also rule out the installation's own storage or search; then only the user's own is left.
  builtInStorage: config.builtInStorage !== false, builtInSearch: config.builtInSearch !== false,
  name: '', description: '', kind: 'DOCUMENT',
  storage: { mode: config.builtInStorage === false ? 'S3' : 'GLOBAL', endpoint: '', region: 'us-east-1', bucket: '', prefix: '', accessKey: '', secretKey: '', pathStyle: true, trust: false },
  search: { mode: config.builtInSearch === false ? 'CUSTOM' : 'GLOBAL', backend: 'elasticsearch', endpoint: '', apiKey: '', username: '', password: '', prefix: '', trust: false },
  tests: { storage: null, searchBackend: null }, testing: { storage: false, searchBackend: false },
  failure: { storage: '', searchBackend: '' }, creating: false, formError: '',
  endpoint() { return '/api/v1/crates'; },
  get hasChoices() { return this.allowStorage || this.allowSearch; },
  // Ignoring certificate errors is offered only when the administrator allows it and the installation does not ignore them anyway.
  get unsafeOffered() { return this.allowUnsafe && !this.globalTrust; },
  get backend() { return this.searchBackends[this.search.backend]; },
  get storageReady() { const s = this.storage; return !!(s.bucket.trim() && s.accessKey.trim() && s.secretKey); },
  get searchReady() {
    const s = this.search;
    if (!s.endpoint.trim()) return false;
    return s.backend !== 'pgvector' || !!s.username.trim();
  },
  get prefixValid() { return this.search.backend !== 'pgvector' || !this.search.prefix || /^[a-z][a-z0-9_]{0,19}$/.test(this.search.prefix); },
  get canCreate() {
    if (!this.name.trim() || this.creating) return false;
    if (this.storage.mode === 'S3' && !this.storageReady) return false;
    if (this.search.mode === 'CUSTOM' && !(this.searchReady && this.prefixValid)) return false;
    return true;
  },
  // Another backend needs another endpoint and other credentials, so the fields of the previous one are cleared.
  backendChanged() {
    Object.assign(this.search, { endpoint: '', apiKey: '', username: '', password: '', prefix: '', trust: false });
    this.stale('searchBackend');
  },
  // A changed field makes an earlier test result stale.
  stale(kind) { this.tests[kind] = null; this.failure[kind] = ''; },
  storagePayload() {
    const s = this.storage;
    return { mode: s.mode, endpoint: s.endpoint, region: s.region, bucket: s.bucket, prefix: s.prefix, accessKey: s.accessKey, secretKey: s.secretKey, pathStyle: s.pathStyle, trustAllCertificates: this.unsafeOffered && s.trust };
  },
  searchPayload() {
    const s = this.search;
    return { mode: s.mode, backend: s.backend, endpoint: s.endpoint, apiKey: s.apiKey, username: s.username, password: s.password, prefix: s.prefix, trustAllCertificates: this.unsafeOffered && s.trust };
  },
  async request(url, body) {
    const response = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' }, body: JSON.stringify(body) });
    let result = {};
    try { result = await response.json(); } catch { /* an empty or non-JSON answer */ }
    return { ok: response.ok, status: response.status, result };
  },
  async test(kind) {
    this.testing[kind] = true; this.tests[kind] = null; this.failure[kind] = '';
    try {
      const url = kind === 'storage' ? '/api/v1/crates/test-storage' : '/api/v1/crates/test-search-backend';
      const { ok, result } = await this.request(url, kind === 'storage' ? this.storagePayload() : this.searchPayload());
      if (ok) this.tests[kind] = result;
      else this.failure[kind] = result.error || 'The test could not be run.';
    } catch { this.failure[kind] = 'The server could not be reached. Check your connection and try again.'; }
    finally {
      this.testing[kind] = false;
      // The result can land below the fold of the scrolling dialog body.
      this.$nextTick(() => this.$refs[kind === 'storage' ? 'storageResult' : 'searchResult']?.scrollIntoView({ block: 'nearest' }));
    }
  },
  async create() {
    if (!this.canCreate) return;
    this.creating = true; this.formError = ''; this.failure.storage = ''; this.failure.searchBackend = '';
    const body = { name: this.name.trim(), description: this.description.trim(), kind: this.kind };
    if (this.storage.mode === 'S3') body.storage = this.storagePayload();
    if (this.search.mode === 'CUSTOM') body.searchBackend = this.searchPayload();
    try {
      const { ok, status, result } = await this.request(this.endpoint(), body);
      if (ok) { window.location.assign(`/crates/${result.id}`); return; }
      if (status === 422 && result.field) {
        // The steps below name the failed check; the message above only has to say what happened to the crate.
        this.failure[result.field] = result.steps
          ? `The crate was not created because the ${result.field === 'storage' ? 'storage' : 'search backend'} test failed. Fix the step marked in red and try again.`
          : result.error;
        this.tests[result.field] = result.steps ? { ok: false, steps: result.steps } : null;
        this.$nextTick(() => this.$refs[result.field === 'storage' ? 'storageResult' : 'searchResult']?.focus());
      } else {
        this.formError = status === 403 ? 'You are not allowed to create crates.' : (result.error || 'The crate could not be created.');
      }
    } catch { this.formError = 'The server could not be reached. Check your connection and try again.'; }
    this.creating = false;
  }
});
// The guided creation page: the same form, one step at a time. The steps follow what the page rendered.
Alpine.data('crateWizard', (config = {}) => {
  const form = crateForm(config);
  const create = form.create;
  return Object.assign(form, {
    step: 'type', furthest: 0, nameMissing: false,
    steps: ['type', 'name', ...(config.allowStorage || config.allowSearch ? ['backends'] : []), 'review'],
    init() {
      // The browser's Back button goes one step back instead of leaving the page and losing the input.
      history.replaceState({ step: 'type' }, '');
      window.addEventListener('popstate', event => { if (this.steps.includes(event.state?.step)) this.show(event.state.step); });
    },
    show(step) {
      this.step = step;
      this.furthest = Math.max(this.furthest, this.steps.indexOf(step));
      this.$nextTick(() => {
        const target = step === 'name' ? this.$root.querySelector('#crate-name') : this.$root.querySelector(`#step-${step}`);
        target?.focus({ preventScroll: true });
        window.scrollTo({ top: 0 });
      });
    },
    go(step) { if (step !== this.step) { history.pushState({ step }, ''); this.show(step); } },
    back() { this.go(this.steps[Math.max(0, this.steps.indexOf(this.step) - 1)]); },
    // Why the button is disabled, in words. A missing name is only said after someone tries to continue.
    blocker() {
      if (this.step !== 'backends' && this.step !== 'review') return '';
      if (!this.name.trim()) return 'The crate still needs a name.';
      if (this.storage.mode === 'S3' && !this.storageReady) return `Enter bucket, access key and secret key${this.builtInStorage ? ', or use the installation storage' : ''}.`;
      if (this.search.mode === 'CUSTOM' && !this.searchReady) return `Complete the search backend${this.builtInSearch ? ', or use the installation default' : ''}.`;
      if (this.search.mode === 'CUSTOM' && !this.prefixValid) return 'Correct the prefix to continue.';
      return '';
    },
    // A later step is open only when everything before it is complete.
    reached(step) { const index = this.steps.indexOf(step); return index <= this.furthest && (index <= 1 || !!this.name.trim()); },
    stateOf(step) { return this.step === step ? 'is-now' : (this.steps.indexOf(step) < this.furthest ? 'is-done' : ''); },
    async advance() {
      if (this.step === 'name' && !this.name.trim()) { this.nameMissing = true; this.$root.querySelector('#crate-name').focus(); return; }
      if (this.blocker()) return;
      if (this.step !== 'review') { this.go(this.steps[this.steps.indexOf(this.step) + 1]); return; }
      await create.call(this);
      // A failed connection test is shown where it can be fixed.
      if ((this.failure.storage || this.failure.searchBackend) && this.steps.includes('backends')) this.go('backends');
    }
  });
});
Alpine.data('createCrate', crateForm);

// The role editor: shows which numbers matter for the switches that are on. The values come from the rendered form.
Alpine.data('roleForm', () => ({
  permissions: [], modelAccess: 'ALL', connectorAccess: 'ALL',
  init() {
    const checked = name => [...this.$root.querySelectorAll(`input[name="${name}"]:checked`)].map(input => input.value);
    this.permissions = checked('permissions');
    this.modelAccess = checked('modelAccess')[0] || 'NONE';
    this.connectorAccess = checked('connectorAccess')[0] || 'ALL';
  },
  get storeMissing() {
    const any = (...names) => names.some(name => this.permissions.includes(name));
    return any('CREATE_CRATES') && !(any('BUILT_IN_STORAGE', 'CUSTOM_STORAGE') && any('BUILT_IN_SEARCH', 'CUSTOM_SEARCH'));
  }
}));

// Duplicates a crate (administrators): one shared dialog on the admin page, opened per crate by a window event.
Alpine.data('duplicateCrate', (config = {}) => {
  const form = crateForm(config);
  Object.assign(form, {
    shown: false, crateId: null, sourceName: '',
    endpoint() { return `/api/v1/crates/${this.crateId}/duplicate`; },
    openFor(detail) {
      Object.assign(this, { crateId: detail.id, sourceName: detail.name, name: `${detail.name} (copy)`, description: detail.description || '',
        formError: '', creating: false, shown: true,
        storage: { mode: 'GLOBAL', endpoint: '', region: 'us-east-1', bucket: '', prefix: '', accessKey: '', secretKey: '', pathStyle: true, trust: false },
        search: { mode: 'GLOBAL', backend: 'elasticsearch', endpoint: '', apiKey: '', username: '', password: '', prefix: '', trust: false },
        tests: { storage: null, searchBackend: null }, failure: { storage: '', searchBackend: '' } });
      this.$nextTick(() => this.$refs.nameInput?.select());
    },
    close() { if (!this.creating) this.shown = false; }
  });
  return form;
});

// Permanent deletion of a crate: the crate name has to be typed before the button works.
Alpine.data('deleteCrate', (config = {}) => ({
  crateId: config.crateId, name: config.name || '', redirect: config.redirect || '/crates',
  open: false, typed: '', busy: false, error: '',
  get confirmed() { return this.typed.trim() === this.name; },
  show() { this.open = true; this.typed = ''; this.error = ''; this.$nextTick(() => this.$refs.confirm?.focus()); },
  hide() { if (!this.busy) this.open = false; },
  async remove() {
    if (!this.confirmed || this.busy) return;
    this.busy = true; this.error = '';
    try {
      const response = await fetch(`/api/v1/crates/${this.crateId}/delete`, { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' }, body: JSON.stringify({ confirmation: this.typed.trim() }) });
      if (response.ok) { window.location.assign(this.redirect); return; }
      let result = {};
      try { result = await response.json(); } catch { /* an empty or non-JSON answer */ }
      this.error = response.status === 403 ? 'You are not allowed to delete this crate.' : (result.error || 'The crate could not be deleted.');
    } catch { this.error = 'The server could not be reached. Check your connection and try again.'; }
    this.busy = false;
  }
}));

// Re-tests the dedicated backends of an existing crate (crate settings page).
Alpine.data('backendRetest', crateId => ({
  busy: false, error: '', results: null,
  async run() {
    this.busy = true; this.error = ''; this.results = null;
    try {
      const response = await fetch(`/api/v1/crates/${crateId}/backends/test`, { method: 'POST', headers: { Accept: 'application/json' } });
      const result = await response.json();
      if (!response.ok) throw new Error(result.error || 'The test could not be run.');
      this.results = result;
    } catch (e) { this.error = e.message || 'The test could not be run.'; }
    finally { this.busy = false; }
  }
}));

window.Alpine = Alpine;
document.addEventListener('alpine:initialized', () => { createIcons({ icons }); formatTimes(); colourDiff(); });
Alpine.start();

const inferredTitle = document.querySelector('main h1, main h2');
const topbarTitle = document.querySelector('[data-page-title]');
if (inferredTitle && topbarTitle && topbarTitle.textContent === 'Workspace')
  topbarTitle.textContent = inferredTitle.textContent.trim();

// Small compatibility bridge for server-rendered dialogs/tabs while their markup is migrated.
document.addEventListener('click', event => {
  const modalTrigger = event.target.closest('[data-ui-toggle="modal"]');
  if (modalTrigger) {
    const modal = document.querySelector(modalTrigger.dataset.uiTarget);
    modal?.classList.add('show');
    modal?.querySelector('[data-autofocus], input:not([type=hidden]), textarea')?.focus();
  }
  const dismiss = event.target.closest('[data-ui-dismiss="modal"]');
  if (dismiss) dismiss.closest('.modal')?.classList.remove('show');
  const tab = event.target.closest('[data-ui-toggle="tab"], [data-ui-toggle="pill"]');
  if (tab) {
    event.preventDefault();
    document.querySelectorAll('[data-ui-toggle="tab"], [data-ui-toggle="pill"]')
      .forEach(node => node.classList.remove('active'));
    tab.classList.add('active');
    document.querySelectorAll('.tab-pane').forEach(node => node.classList.remove('show', 'active'));
    document.querySelector(tab.dataset.uiTarget)?.classList.add('show', 'active');
    history.replaceState(null, '', tab.dataset.uiTarget);
  }
});
// A link such as /admin#roles opens that tab.
if (/^#[a-z][\w-]*$/.test(location.hash)) document.querySelector(`[data-ui-toggle="pill"][data-ui-target="${location.hash}"]`)?.click();
document.addEventListener('click', event => {
  if (event.target.classList.contains('modal')) event.target.classList.remove('show');
});

document.addEventListener('keydown', event => {
  if (event.key !== 'Escape') return;
  document.querySelectorAll('.modal.show').forEach(modal => modal.classList.remove('show'));
});


const loginNetworkCanvas = document.getElementById('login-network-canvas');
if (loginNetworkCanvas) {
  const context = loginNetworkCanvas.getContext('2d');
  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
  let width = 0, height = 0, frame = 0, nodes = [], packets = [], lastTime = 0;
  let seed = 0x43c0ffee;
  const random = () => ((seed = Math.imul(seed ^ seed >>> 15, 1 | seed), seed ^= seed + Math.imul(seed ^ seed >>> 7, 61 | seed), ((seed ^ seed >>> 14) >>> 0) / 4294967296));

  const createScene = () => {
    seed = 0x43c0ffee;
    const count = Math.max(14, Math.min(32, Math.round(width / 72)));
    nodes = Array.from({ length: count }, (_, index) => ({
      x: random() * width, y: (.14 + random() * .82) * height,
      vx: (random() - .5) * 7, vy: (random() - .5) * 4,
      radius: index % 7 === 0 ? 2.8 : 1.7 + random() * .7,
      accent: index % 4 === 0
    }));
    packets = Array.from({ length: Math.max(3, Math.round(width / 380)) }, (_, index) => ({
      from: index % count, to: (index * 5 + 7) % count, progress: random(), speed: .045 + random() * .035
    }));
  };

  const resizeNetwork = () => {
    const bounds = loginNetworkCanvas.getBoundingClientRect();
    const ratio = Math.min(devicePixelRatio || 1, 2);
    width = Math.max(1, bounds.width); height = Math.max(1, bounds.height);
    loginNetworkCanvas.width = Math.round(width * ratio);
    loginNetworkCanvas.height = Math.round(height * ratio);
    context.setTransform(ratio, 0, 0, ratio, 0, 0);
    createScene(); drawNetwork(0);
  };

  const connections = () => {
    const result = [], reach = Math.min(190, Math.max(115, width / 7));
    for (let first = 0; first < nodes.length; first++) for (let second = first + 1; second < nodes.length; second++) {
      const a = nodes[first], b = nodes[second], distance = Math.hypot(a.x - b.x, a.y - b.y);
      if (distance < reach) result.push({ first, second, strength: 1 - distance / reach });
    }
    return result;
  };

  function drawNetwork(delta) {
    context.clearRect(0, 0, width, height);
    if (!reducedMotion.matches) nodes.forEach(node => {
      node.x += node.vx * delta; node.y += node.vy * delta;
      if (node.x < -12 || node.x > width + 12) node.vx *= -1;
      if (node.y < height * .08 || node.y > height + 8) node.vy *= -1;
    });
    const edges = connections();
    edges.forEach(edge => {
      const a = nodes[edge.first], b = nodes[edge.second];
      context.beginPath(); context.moveTo(a.x, a.y); context.lineTo(b.x, b.y);
      context.strokeStyle = `rgba(${a.accent || b.accent ? '113,128,255' : '53,201,194'},${.08 + edge.strength * .22})`;
      context.lineWidth = .65 + edge.strength * .65; context.stroke();
    });
    nodes.forEach(node => {
      context.beginPath(); context.arc(node.x, node.y, node.radius, 0, Math.PI * 2);
      context.fillStyle = node.accent ? 'rgba(134,146,255,.82)' : 'rgba(89,222,212,.76)';
      context.shadowColor = node.accent ? '#7180ff' : '#35c9c2'; context.shadowBlur = 9; context.fill();
    });
    context.shadowBlur = 12;
    if (!reducedMotion.matches && edges.length) packets.forEach(packet => {
      packet.progress = (packet.progress + packet.speed * delta) % 1;
      const edge = edges[(packet.from + packet.to) % edges.length], a = nodes[edge.first], b = nodes[edge.second];
      const x = a.x + (b.x - a.x) * packet.progress, y = a.y + (b.y - a.y) * packet.progress;
      context.beginPath(); context.arc(x, y, 2.2, 0, Math.PI * 2); context.fillStyle = 'rgba(190,255,250,.95)'; context.shadowColor = '#7debe2'; context.fill();
    });
    context.shadowBlur = 0;
  }

  const animateNetwork = time => {
    const delta = Math.min((time - lastTime) / 1000 || 0, .04); lastTime = time;
    drawNetwork(delta);
    if (!reducedMotion.matches && !document.hidden) frame = requestAnimationFrame(animateNetwork);
  };
  const syncNetworkMotion = () => {
    cancelAnimationFrame(frame); lastTime = 0; drawNetwork(0);
    if (!reducedMotion.matches && !document.hidden) frame = requestAnimationFrame(animateNetwork);
  };
  new ResizeObserver(resizeNetwork).observe(loginNetworkCanvas);
  reducedMotion.addEventListener('change', syncNetworkMotion);
  document.addEventListener('visibilitychange', syncNetworkMotion);
  syncNetworkMotion();
}

// Model suggestions: an input with data-model-suggest offers the models of the endpoint entered next to
// it. The field stays a plain text input, so any other name can be typed.
function modelSuggestions(input, index) {
  const { modelSuggest: endpoint, urlField, keyField, target, targetField, modelId } = input.dataset;
  const url = document.querySelector(urlField), key = document.querySelector(keyField);
  const token = input.form?.querySelector('input[name="_csrf"]');
  if (!url || !key || !token) return;
  const list = document.createElement('datalist');
  list.id = `model-suggestions-${index}`;
  const status = document.createElement('p');
  status.className = input.classList.contains('form-control') ? 'form-text' : 'field-help';
  status.setAttribute('role', 'status');
  input.setAttribute('list', list.id);
  input.setAttribute('autocomplete', 'off');
  input.after(list, status);

  let loaded = null, latest = 0;
  const load = async () => {
    if (input.readOnly) return;
    const type = targetField ? document.querySelector(targetField).value : target;
    const address = url.value.trim();
    const signature = JSON.stringify([type, address, key.value]);
    if (signature === loaded) return;
    loaded = signature;
    const request = ++latest;
    list.replaceChildren();
    status.textContent = address ? 'Loading models…' : '';
    if (!address) return;
    const body = new URLSearchParams({ _csrf: token.value, baseUrl: address, apiKey: key.value, target: type || '' });
    if (modelId) body.set('modelId', modelId);
    let message, failed = true;
    try {
      const response = await fetch(endpoint, { method: 'POST', body, headers: { Accept: 'application/json' } });
      const result = await response.json();
      if (request !== latest) return;
      if (!response.ok) throw new Error(result.error || 'Models could not be loaded');
      list.replaceChildren(...result.models.map(name => new Option(name, name)));
      failed = false;
      message = result.models.length === 0 ? 'The endpoint lists no models. Type the name.'
        : `${result.models.length} model${result.models.length === 1 ? '' : 's'} found. Clear the field to see all.`;
    } catch (error) {
      if (request !== latest) return;
      // A response that is not JSON is a sign-in page or a refusal; its parse error helps nobody.
      message = `${error instanceof SyntaxError ? 'Models could not be loaded' : error.message}. You can still type the name.`;
    }
    if (failed) loaded = null;
    status.textContent = message;
  };

  const refresh = [url, key];
  if (targetField) refresh.push(document.querySelector(targetField));
  refresh.forEach(field => field.addEventListener('change', load));
  input.addEventListener('focus', load);
}

document.querySelectorAll('input[data-model-suggest]').forEach(modelSuggestions);
