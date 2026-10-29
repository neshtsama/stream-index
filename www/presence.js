/* StreamIndex presence: tells the database "this device is online" so admins can see who is around.
   Sends only a random device id (no IP, no device details). Signed-in users are linked by the server
   from their login token, never from anything this script claims. */
(function () {
    'use strict';
    var URL_ = 'https://iqmxvknctktpriijalic.supabase.co';
    var KEY = 'sb_publishable_IXicSQIcfL_yhFUgRH8Qfg_3qwmqqML';
    var TOKEN_KEY = 'sb-iqmxvknctktpriijalic-auth-token';
    var EVERY_MS = 45000;

    function deviceId() {
        try {
            var id = localStorage.getItem('si_device_id');
            if (!id || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) {
                id = (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : null;
                if (!id) return null;
                localStorage.setItem('si_device_id', id);
            }
            return id;
        } catch (e) { return null; }
    }

    // none = signed out, expired = signed in but the stored token ran out (this page cannot refresh it), ok = usable
    function readLogin() {
        try {
            var t = JSON.parse(localStorage.getItem(TOKEN_KEY) || 'null');
            if (!t || !t.access_token) return { state: 'none' };
            if ((t.expires_at || 0) * 1000 < Date.now() + 15000) return { state: 'expired' };
            return { state: 'ok', token: t.access_token };
        } catch (e) { return { state: 'none' }; }
    }

    async function beat() {
        if (document.visibilityState === 'hidden' || navigator.onLine === false) return;
        var id = deviceId(); if (!id) return;
        var login = readLogin();
        var headers = { 'apikey': KEY, 'Content-Type': 'application/json' };
        if (login.state === 'ok') headers['Authorization'] = 'Bearer ' + login.token;
        var ctl = new AbortController();
        var timer = setTimeout(function () { ctl.abort(); }, 5000);
        try {
            await fetch(URL_ + '/rest/v1/rpc/heartbeat', {
                method: 'POST', headers: headers, signal: ctl.signal,
                body: JSON.stringify({ p_session: id, p_keep: login.state === 'expired' })
            });
        } catch (e) { /* offline or slow: skip this beat */ }
        finally { clearTimeout(timer); }
    }

    beat();
    setInterval(beat, EVERY_MS);
    document.addEventListener('visibilitychange', function () { if (document.visibilityState === 'visible') beat(); });
})();
