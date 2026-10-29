/**
 * ============================================================================
 *  USERNAME VALIDATION & IMPERSONATION LOCKDOWN — HARDENED v5 (Part 5)
 * ============================================================================
 *  Drop-in replacement for Part 4. Same public names:
 *     validateUsername()   onSignUpSubmitted()   bindLiveValidation()
 *  Load with <script src="..."> (globals are attached to window), or
 *  require() it in Node (that is how the test file runs it).
 *
 *  Pipeline (every step fails closed):
 *    1. Type + raw-length guard         (before trim / regex: no huge inputs)
 *    2. Strict ASCII allowlist          (no consecutive separators, must start
 *                                        and end alphanumeric, >= 1 letter)
 *    3. Confusable "skeleton" folding   (leet, rn->m, vv->w, cl->d, l/1/I->i,
 *                                        digit insertion, separator stripping)
 *    4. Tiered reserved-word matching   (literal / generic / authority /
 *                                        boundary / contains + benign list)
 *
 *  !! Client-side validation is UX, NOT security. The real lock is the SQL in
 *  username-lockdown.sql, which implements the SAME algorithm in Postgres. !!
 * ============================================================================
 */
(function (factory) {
  'use strict';
  var api = factory();
  if (typeof module === 'object' && module && module.exports) module.exports = api;
  if (typeof window !== 'undefined') {
    window.validateUsername = api.validateUsername;
    window.onSignUpSubmitted = api.onSignUpSubmitted;
    window.bindLiveValidation = api.bindLiveValidation;
  }
})(function () {
  'use strict';

  /* -------------------------------------------------------------------------
   * CONFIGURATION
   * ----------------------------------------------------------------------- */
  const MIN_LEN = 3;
  const MAX_LEN = 20;
  const MAX_RAW_LEN = 128;     // hard cap checked BEFORE trim()/regex
  const COLLAPSE_MIN_LEN = 5;  // run-collapse only for words this long (keeps
                               // "mood" from matching "mod", "rot" from "root")

  // ASCII only, written with explicit classes. Do NOT switch to the /i flag
  // together with /u: Unicode case folding makes U+212A (Kelvin sign) match
  // [k] and U+017F (long s) match [s].
  // Alnum groups joined by SINGLE separators => no "a__b", "-user", "user_".
  // The pattern is unambiguous, so matching is linear-time (no ReDoS).
  const USERNAME_REGEX = /^[a-zA-Z0-9]+(?:[_-][a-zA-Z0-9]+)*$/;
  const HAS_LETTER_REGEX = /[a-zA-Z]/;

  // YOUR app / platform names. Blocked as exact, segment, and anywhere inside
  // a name (so "xStream-Index_team" cannot happen). Edit this list.
  const BRAND_NAMES = ['streamindex', 'supabase'];

  // ---- Word lists. Letters a-z only (validated at load). Edit freely. -------

  // Names with digits can't be folded safely ("pop3" would fold to "pope"),
  // so they are compared against the plain squashed name only.
  const LITERAL_WORDS = ['system32', 'win32', 'ns1', 'ns2', 'pop3', 'auth0',
                         'ec2user', 'ipv4', 'ipv6'];

  // AUTHORITY: trust / staff / system spoofing. Blocked as the whole name,
  // as any separator-delimited segment, and with digits inserted or appended
  // ("root1", "sudo-99", "ad1min"). Long words also survive run-collapse.
  const AUTHORITY_BASE = [
    'admin', 'administrator', 'root', 'system', 'sysadmin', 'superuser', 'sudo',
    'moderator', 'mod', 'support', 'staff', 'security', 'official', 'owner',
    'master', 'webmaster', 'helpdesk', 'operator', 'postmaster', 'hostmaster',
  ];

  // BOUNDARY: also blocked as a prefix/suffix ("supportteam", "teamstaff").
  // Kept short on purpose: "auth", "master", "owner", "service" are NOT here
  // because they would block "author", "mastermind", "homeowner".
  const BOUNDARY_BASE = ['support', 'staff', 'security'];

  // CONTAINS: distinctive words blocked ANYWHERE inside the name.
  const CONTAINS_BASE = [
    'admin', 'administrator', 'moderator', 'official', 'sysadmin', 'superuser',
    'webmaster', 'helpdesk', 'postmaster', 'hostmaster', 'noreply',
  ];

  // BENIGN: legitimate words that contain a CONTAINS word. Removed before the
  // contains/boundary scan, so "badminton" passes but "badmintonadmin" does not.
  const BENIGN_WORDS = ['badminton'];

  // GENERIC: reserved only as the WHOLE name (after folding). Routes, special
  // values, service accounts, role mailboxes, JS object keys.
  const GENERIC_WORDS = [
    // special values
    'api', 'null', 'undefined', 'nil', 'none', 'void', 'true', 'false', 'nan',
    'infinity', 'anonymous', 'guest', 'everyone', 'all', 'here', 'channel',
    'me', 'self', 'nobody', 'bot', 'verified',
    // auth / account plumbing
    'account', 'accounts', 'auth', 'oauth', 'sso', 'login', 'logout',
    'register', 'signin', 'signup', 'signout', 'password', 'email', 'verify',
    'reset', 'callback', 'webhook',
    // routes
    'settings', 'dashboard', 'profile', 'profiles', 'user', 'users', 'username',
    'home', 'about', 'help', 'terms', 'privacy', 'contact', 'search', 'explore',
    'upload', 'download', 'notifications', 'messages', 'inbox', 'feed', 'status',
    'health', 'billing', 'payments', 'checkout', 'static', 'public', 'private',
    'config', 'internal', 'backup', 'assets',
    // hosts / OS / services / RFC 2142 role mailboxes
    'www', 'ftp', 'smtp', 'imap', 'mail', 'dns', 'cdn', 'localhost', 'daemon',
    'postfix', 'network', 'service', 'localservice', 'networkservice', 'sshd',
    'postgres', 'mysql', 'redis', 'nginx', 'apache', 'wwwdata', 'abuse', 'noc',
    'info', 'sales', 'marketing',
    // JS object keys (matters if usernames are ever used as object keys)
    'constructor', 'prototype', 'proto', 'tostring', 'valueof', 'hasownproperty',
  ];

  /* -------------------------------------------------------------------------
   * NORMALIZATION  (mirrored 1:1 by username_fold() in the SQL file)
   * ----------------------------------------------------------------------- */
  const LEET = { '0': 'o', '1': 'i', '3': 'e', '4': 'a', '5': 's',
                 '6': 'g', '7': 't', '8': 'b', '9': 'g' };

  function squash(str) { return str.toLowerCase().replace(/[^a-z0-9]/g, ''); }
  function leet(s)     { return s.replace(/[0-9]/g, function (d) { return LEET[d] || d; }); }
  // Visual confusables in ASCII: rn~m, vv~w, cl~d, and l/1/I~i.
  function confuse(s) {
    return s.replace(/rn/g, 'm').replace(/vv/g, 'w').replace(/cl/g, 'd').replace(/l/g, 'i');
  }
  function collapse(s) { return s.replace(/(.)\1+/g, '$1'); }

  // A = digits become letters (adm1n -> admin)
  // B = digits deleted        (ad1min, a2dmin -> admin)
  function views(str) {
    const sq = squash(str);
    const A = confuse(leet(sq));
    const B = confuse(sq.replace(/[0-9]/g, ''));
    return { sq: sq, A: A, B: B, Ac: collapse(A), Bc: collapse(B) };
  }

  /* -------------------------------------------------------------------------
   * WORD-LIST PREPARATION (fails loudly on a bad edit)
   * ----------------------------------------------------------------------- */
  function uniq(list) { return Array.from(new Set(list)); }
  function assertLetters(list, label) {
    list.forEach(function (w) {
      if (!/^[a-z]+$/.test(w)) {
        throw new Error('[username-guard] ' + label + ' entries must be a-z only, got: ' + w);
      }
    });
  }
  function prep(word) {
    const plain = confuse(leet(word));
    return Object.freeze({
      word: word,
      plain: plain,
      collapsed: collapse(plain),
      useCollapsed: word.length >= COLLAPSE_MIN_LEN,
    });
  }

  const LISTS = Object.freeze({
    literal:   uniq(LITERAL_WORDS),
    generic:   uniq(GENERIC_WORDS),
    authority: uniq(AUTHORITY_BASE.concat(BRAND_NAMES)),
    boundary:  uniq(BOUNDARY_BASE),
    contains:  uniq(CONTAINS_BASE.concat(BRAND_NAMES)),
    benign:    uniq(BENIGN_WORDS).sort(),
  });
  ['generic', 'authority', 'boundary', 'contains', 'benign'].forEach(function (k) {
    assertLetters(LISTS[k], k);
  });
  LISTS.literal.forEach(function (w) {
    if (!/^[a-z0-9]+$/.test(w)) throw new Error('[username-guard] bad literal: ' + w);
  });

  const LITERAL   = new Set(LISTS.literal);
  const GENERIC   = LISTS.generic.map(prep);
  const AUTHORITY = LISTS.authority.map(prep);
  const BOUNDARY  = LISTS.boundary.map(prep);
  const CONTAINS  = LISTS.contains.map(prep);
  const BENIGN    = LISTS.benign.map(prep);

  /* -------------------------------------------------------------------------
   * RESERVED-NAME MATCHING
   * ----------------------------------------------------------------------- */
  // Generic words: whole name, view A only, no collapse (keeps false
  // positives low). Authority words: views A and B, long words also collapsed.
  function hitGeneric(e, v) {
    return v.A === e.plain;
  }
  function hitAuthority(e, v) {
    if (v.A === e.plain || v.B === e.plain) return true;
    return e.useCollapsed && (v.Ac === e.collapsed || v.Bc === e.collapsed);
  }
  function stripBenign(s) {
    BENIGN.forEach(function (b) { s = s.split(b.collapsed).join(''); });
    return s;
  }

  /** Returns { tier, word } for the first rule that fires, or null if clean. */
  function matchReserved(name) {
    const lower = name.toLowerCase();
    const whole = views(lower);

    // 0) digit-bearing literals (system32, ns1, auth0 ...)
    if (LITERAL.has(whole.sq)) return { tier: 'literal', word: whole.sq };

    // 1) whole name
    for (const e of AUTHORITY) if (hitAuthority(e, whole)) return { tier: 'authority', word: e.word };
    for (const e of GENERIC)   if (hitGeneric(e, whole))   return { tier: 'generic',   word: e.word };

    // 2) each separator-delimited segment (authority words only)
    for (const seg of lower.split(/[_-]/)) {
      if (!seg) continue;
      const sv = views(seg);
      for (const e of AUTHORITY) if (hitAuthority(e, sv)) return { tier: 'segment', word: e.word };
    }

    // 3) contains + prefix/suffix on run-collapsed views, benign words removed
    const scans = [stripBenign(whole.Ac), stripBenign(whole.Bc)];
    for (const s of scans) {
      for (const e of CONTAINS) if (s.indexOf(e.collapsed) !== -1) return { tier: 'contains', word: e.word };
      for (const e of BOUNDARY) {
        if (s.startsWith(e.collapsed) || s.endsWith(e.collapsed)) return { tier: 'boundary', word: e.word };
      }
    }
    return null;
  }

  /* -------------------------------------------------------------------------
   * PUBLIC: validateUsername
   *   { valid: true,  cleanUsername, canonicalUsername }
   *   { valid: false, code, reason }
   *   codes: TYPE | EMPTY | TOO_SHORT | TOO_LONG | FORMAT | NUMERIC_ONLY | RESERVED
   *
   *   Store/look up users by canonicalUsername (lowercase); show cleanUsername.
   * ----------------------------------------------------------------------- */
  function fail(code, reason) { return Object.freeze({ valid: false, code: code, reason: reason }); }
  const LENGTH_MSG = 'Username must be ' + MIN_LEN + '–' + MAX_LEN + ' characters.';

  function validateUsername(username) {
    if (typeof username !== 'string') return fail('TYPE', 'Username is required.');

    // Cap work BEFORE trim()/regex so megabyte inputs are rejected in O(1).
    if (username.length > MAX_RAW_LEN) return fail('TOO_LONG', LENGTH_MSG);

    const clean = username.trim();
    if (clean.length === 0)       return fail('EMPTY', 'Username is required.');
    if (clean.length < MIN_LEN)   return fail('TOO_SHORT', LENGTH_MSG);
    if (clean.length > MAX_LEN)   return fail('TOO_LONG', LENGTH_MSG);

    if (!USERNAME_REGEX.test(clean)) {
      return fail('FORMAT',
        'Use letters, numbers, and single underscores or hyphens. ' +
        'It must start and end with a letter or number.');
    }
    if (!HAS_LETTER_REGEX.test(clean)) {
      return fail('NUMERIC_ONLY', 'Username must include at least one letter.');
    }
    if (matchReserved(clean) !== null) {
      // Deliberately do NOT say which rule or word matched.
      return fail('RESERVED', 'This username is reserved and cannot be registered.');
    }
    return Object.freeze({
      valid: true,
      cleanUsername: clean,
      canonicalUsername: clean.toLowerCase(),
    });
  }

  /* -------------------------------------------------------------------------
   * SIGN-UP HANDLER
   * ----------------------------------------------------------------------- */
  function setError(errorEl, inputEl, message) {
    if (errorEl) {
      errorEl.textContent = message;            // textContent ONLY, never innerHTML
      if (!errorEl.getAttribute('role')) errorEl.setAttribute('role', 'alert');
    }
    if (inputEl && typeof inputEl.setAttribute === 'function') {
      if (message) inputEl.setAttribute('aria-invalid', 'true');
      else inputEl.removeAttribute('aria-invalid');
    }
  }

  function createSignUpHandler(register) {
    let inFlight = false; // double-submit lock

    return function onSubmit(event) {
      if (event && typeof event.preventDefault === 'function') event.preventDefault();
      if (inFlight) return;
      if (typeof document === 'undefined') return;

      const target = event && (event.currentTarget || event.target);
      const scope = (target && typeof target.querySelector === 'function') ? target : document;

      const input = scope.querySelector('#auth-username') || document.getElementById('auth-username');
      const errorEl = scope.querySelector('.auth-error') || document.querySelector('.auth-error');
      const submitBtn = scope.querySelector('[type="submit"]') || document.getElementById('auth-submit');

      const raw = (input && typeof input.value === 'string') ? input.value : '';
      const result = validateUsername(raw);

      if (!result.valid) {
        setError(errorEl, input, result.reason);
        if (input && typeof input.focus === 'function') input.focus();
        return;
      }
      setError(errorEl, input, '');

      inFlight = true;
      if (submitBtn) submitBtn.disabled = true;

      // .then() turns a SYNCHRONOUS throw inside register() into a rejection,
      // so the lock below is always released. (Part 4 could stay locked forever.)
      Promise.resolve()
        .then(function () { return register(result.cleanUsername); }) // sanitized value only
        .catch(function (err) {
          console.error('[signup] registration failed:', err);        // dev console only
          setError(errorEl, input, 'Registration failed. Please try again.');
        })
        .finally(function () {
          inFlight = false;
          if (submitBtn) submitBtn.disabled = false;
        });
    };
  }

  // Default handler: calls your global proceedWithRegistration(username).
  const onSignUpSubmitted = createSignUpHandler(function (username) {
    if (typeof proceedWithRegistration !== 'function') {
      throw new Error('proceedWithRegistration() is not defined');
    }
    return proceedWithRegistration(username);
  });

  /* -------------------------------------------------------------------------
   * OPTIONAL: debounced live validation. Returns an unbind() function.
   * ----------------------------------------------------------------------- */
  function bindLiveValidation(inputEl, errorEl, debounceMs) {
    if (!inputEl) return function noop() {};
    const wait = typeof debounceMs === 'number' ? debounceMs : 350;
    let timer = null;
    function onInput() {
      clearTimeout(timer);
      timer = setTimeout(function () {
        const el = errorEl || document.querySelector('.auth-error');
        if (inputEl.value === '') { setError(el, inputEl, ''); return; }
        const r = validateUsername(inputEl.value);
        setError(el, inputEl, r.valid ? '' : r.reason);
      }, wait);
    }
    inputEl.addEventListener('input', onInput);
    return function unbind() { clearTimeout(timer); inputEl.removeEventListener('input', onInput); };
  }

  return Object.freeze({
    validateUsername: validateUsername,
    createSignUpHandler: createSignUpHandler,
    onSignUpSubmitted: onSignUpSubmitted,
    bindLiveValidation: bindLiveValidation,
    // exposed for tests / SQL seed generation; not part of the public contract
    _internals: Object.freeze({ matchReserved: matchReserved, views: views, lists: LISTS }),
  });
});

/*
 * ----------------------------------------------------------------------------
 *  Re-check at the point of use (defense in depth). In YOUR code:
 *
 *  async function proceedWithRegistration(username) {
 *    const v = validateUsername(username);             // cheap, pure
 *    if (!v.valid) throw new Error('invalid username');
 *    const { error } = await supabase.auth.signUp({
 *      email, password,
 *      options: { data: { username: v.cleanUsername } }
 *    });
 *    if (error) throw error;
 *  }
 *
 *  Remember: user_metadata is user-editable. NEVER base authorization on it.
 * ----------------------------------------------------------------------------
 */