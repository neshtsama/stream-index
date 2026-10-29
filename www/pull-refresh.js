/* pull-refresh.js
 * Swipe down from the very top of the page to refresh it, like a mobile browser:
 * a small circle follows your finger, and when you pull far enough and let go it
 * spins and the page reloads. Load with <script src="pull-refresh.js"></script>.
 */
(function () {
    'use strict';
    if (window.__pullRefreshInstalled) return;
    window.__pullRefreshInstalled = true;

    var THRESHOLD = 64;     // how far the circle must be pulled (px) for a release to refresh
    var MAX_PULL = 96;      // the circle never moves further than this
    var RESISTANCE = 0.5;   // finger distance -> circle distance
    var SIZE = 40;          // circle diameter (px)

    var style = document.createElement('style');
    style.textContent =
        'html, body { overscroll-behavior-y: none; }' +
        '#ptr-indicator { position: fixed; top: env(safe-area-inset-top, 0px); left: 50%; width: ' + SIZE + 'px; height: ' + SIZE + 'px;' +
        ' margin-left: -' + (SIZE / 2) + 'px; border-radius: 50%; background: #1f2023; box-shadow: 0 2px 10px rgba(0,0,0,0.55);' +
        ' z-index: 100000; display: flex; align-items: center; justify-content: center; pointer-events: none; opacity: 0;' +
        ' transform: translateY(-' + SIZE + 'px); will-change: transform, opacity; }' +
        '#ptr-indicator.ptr-animate { transition: transform .25s ease, opacity .25s ease; }' +
        '#ptr-indicator .ptr-ring { width: 22px; height: 22px; box-sizing: border-box; border-radius: 50%;' +
        ' border: 3px solid rgba(255,255,255,0.25); border-top-color: #e50914; }' +
        '#ptr-indicator.ptr-spinning .ptr-ring { animation: ptr-spin .7s linear infinite; }' +
        '@keyframes ptr-spin { to { transform: rotate(360deg); } }';
    document.head.appendChild(style);

    var indicator = document.createElement('div');
    indicator.id = 'ptr-indicator';
    var ring = document.createElement('div');
    ring.className = 'ptr-ring';
    indicator.appendChild(ring);
    document.body.appendChild(indicator);

    var startX = 0, startY = 0, pull = 0;
    var tracking = false, decided = false, vertical = false, refreshing = false;

    function pageScrollTop() {
        var se = document.scrollingElement || document.documentElement;
        return Math.max(se.scrollTop || 0, document.body.scrollTop || 0);
    }

    // Menus, drawers and pop-ups that scroll on their own should keep their own scrolling
    function insideInnerScroller(node) {
        while (node && node !== document.body && node !== document.documentElement) {
            if (node.nodeType === 1) {
                var oy = getComputedStyle(node).overflowY;
                if ((oy === 'auto' || oy === 'scroll') && node.scrollHeight > node.clientHeight + 1) return true;
            }
            node = node.parentNode;
        }
        return false;
    }

    function render() {
        indicator.classList.remove('ptr-animate');
        var y = Math.min(pull, MAX_PULL);
        indicator.style.opacity = String(Math.min(1, pull / THRESHOLD));
        indicator.style.transform = 'translateY(' + (y - SIZE + 12) + 'px)';
        ring.style.transform = 'rotate(' + Math.round(pull * 4) + 'deg)';
    }

    function reset() {
        indicator.classList.add('ptr-animate');
        indicator.style.opacity = '0';
        indicator.style.transform = 'translateY(-' + SIZE + 'px)';
        setTimeout(function () { indicator.classList.remove('ptr-animate'); ring.style.transform = ''; }, 300);
    }

    function startRefresh() {
        refreshing = true;
        indicator.classList.add('ptr-animate', 'ptr-spinning');
        ring.style.transform = '';
        indicator.style.opacity = '1';
        indicator.style.transform = 'translateY(' + (THRESHOLD - SIZE + 28) + 'px)';
        setTimeout(function () { location.reload(); }, 450);
    }

    document.addEventListener('touchstart', function (e) {
        if (refreshing || e.touches.length !== 1) { tracking = false; return; }
        if (pageScrollTop() > 1 || insideInnerScroller(e.target)) { tracking = false; return; }
        startX = e.touches[0].clientX;
        startY = e.touches[0].clientY;
        pull = 0; tracking = true; decided = false; vertical = false;
    }, { passive: true });

    document.addEventListener('touchmove', function (e) {
        if (!tracking) return;
        var dx = e.touches[0].clientX - startX;
        var dy = e.touches[0].clientY - startY;
        if (!decided) {
            if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
            decided = true;
            vertical = dy > 0 && Math.abs(dy) > Math.abs(dx);
            if (!vertical) { tracking = false; return; }
        }
        if (pageScrollTop() > 1 || dy <= 0) { tracking = false; reset(); return; }
        pull = dy * RESISTANCE;
        render();
    }, { passive: true });

    function finish() {
        if (!tracking) return;
        tracking = false;
        if (decided && vertical && pull >= THRESHOLD) startRefresh();
        else if (pull > 0) reset();
    }
    document.addEventListener('touchend', finish, { passive: true });
    document.addEventListener('touchcancel', finish, { passive: true });
})();
