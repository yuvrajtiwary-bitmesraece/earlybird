// /live (issue #94): a filter applies as soon as it changes, and the list refreshes every 3 minutes, but never while
// you're typing a search, never in a background tab, and never over a change you haven't applied yet. Without
// JavaScript, the "Show jobs" button and the browser's reload do the same. Served from this site, so the CSP holds.
// Only the first page refreshes (issue #169): new jobs push the older pages' rows along, so one would shift under you.
// Issue #234: boards are checked every 3 minutes, so a refresh every minute mostly reloaded the same list, and a tab
// left open all day cost half the site's daily byte budget. It refreshes every 3 minutes now, and stops after 30
// minutes without a click, key, wheel or touch; coming back to the tab refreshes a stale list at once.
(() => {
  const EVERY = 3 * 60 * 1000;
  const IDLE = 30 * 60 * 1000;
  const ACTIVE = 'earlybird-live-active';
  const AUTO = 'earlybird-live-auto';
  const form = document.querySelector('.filter-bar');
  const main = document.getElementById('content');
  const refresh = main === null || main.dataset.refresh !== 'false';
  const loadedAt = Date.now();
  let unsaved = false;
  let lastActive = loadedAt;

  const store = {
    get: key => { try { return sessionStorage.getItem(key); } catch (e) { return null; } },
    set: (key, value) => { try { sessionStorage.setItem(key, value); } catch (e) { /* storage blocked */ } },
    remove: key => { try { sessionStorage.removeItem(key); } catch (e) { /* storage blocked */ } },
  };
  const markActive = () => {
    lastActive = Date.now();
    store.set(ACTIVE, String(lastActive));
  };
  // A reload of our own keeps the time of the last real activity; anything else (a link, a filter, the browser's
  // reload button) counts as activity.
  const remembered = Number(store.get(ACTIVE));
  if (store.get(AUTO) !== null && remembered > 0) {
    lastActive = remembered;
  } else {
    markActive();
  }
  store.remove(AUTO);
  // Not 'scroll': a reload restores the scroll position and fires one, which would keep an idle tab refreshing.
  ['pointerdown', 'keydown', 'wheel', 'touchstart'].forEach(type =>
    addEventListener(type, markActive, { passive: true }));

  if (form) {
    form.querySelectorAll('select').forEach(select => select.addEventListener('change', () => form.submit()));
    form.addEventListener('input', event => {
      if (event.target.name === 'q') {
        unsaved = true;
      }
    });
  }
  const reloadIfDue = () => {
    const typing = form !== null && form.contains(document.activeElement);
    const now = Date.now();
    if (refresh && !unsaved && !typing && document.visibilityState === 'visible'
        && now - loadedAt >= EVERY && now - lastActive < IDLE) {
      store.set(AUTO, '1');
      location.reload();
    }
  };
  setInterval(reloadIfDue, 30000);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      markActive();
      reloadIfDue();
    }
  });
})();
