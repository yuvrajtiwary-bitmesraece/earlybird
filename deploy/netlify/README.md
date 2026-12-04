# earlybirdjobs.netlify.app

<https://earlybirdjobs.netlify.app> is EarlyBird's website under a shorter name. It's the link for sharing (issue #91).

## How it works

The Netlify project `earlybirdjobs` holds only the two files in this folder:

- **`_redirects`** proxies every path to the app on Render (`/* https://earlybird-22ht.onrender.com/:splat 200!`).
  Visitors stay on the Netlify address and see Render's live pages, so there is one site and one source of truth.
  `/live?role=backend` works too, because query strings are passed through.
- **`index.html`** is a fallback. It's never served while the proxy rule is in place.

Render's responses arrive unchanged, security headers included. The CSP's `'self'` still holds, because every
stylesheet and link on the pages is a relative path, which the proxy also serves.

## Updating it

The files change only if the Render address does. To publish them:

1. Zip the two files: `_redirects` and `index.html`, not this README.
2. Open the `earlybirdjobs` project on Netlify, go to **Deploys**, and drop the zip there.

The project isn't connected to the repository, so ordinary pushes don't deploy it and don't use Netlify's free
allowance.

## Limits

- **Costs:** both Netlify's free plan and Render's outbound traffic count every proxied page. The pages are 2–5 KB
  compressed, so a link on a resume or in a post is nowhere near either limit.
- **Shared per-address limit:** Render's per-address limits (issue #56) see Netlify's servers, not each visitor. So
  everyone who comes through Netlify shares one address's burst of 60 pages and then 1 a second. That's fine for a
  shared link, but if traffic through Netlify grows, the app should trust the visitor's address from a signed Netlify
  proxy header. The files a page pulls in (logo tiles, pictures, stylesheet, script, icons) have their own allowance
  of 300 and then 5 a second (issue #184), since /live alone links about 60 tiles.
- **Edge caching:** Netlify doesn't keep proxied files for a plain `Cache-Control`. So the app repeats a year-long,
  immutable one in `Netlify-CDN-Cache-Control` (issue #184), and Netlify can serve the versioned cards, logos, tiles
  and pictures from its edge without asking Render again.
