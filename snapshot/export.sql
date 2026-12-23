-- Published-pages export for ONE brand, read by the wiki ZIM snapshot job (wiki-bff #39).
--
-- Run with:  psql -X -q -A -t -v ON_ERROR_STOP=1 -v domain=<brand-domain> -f export.sql
-- Output:    JSON Lines on stdout, one object per line:
--              {"kind":"page", "domain", "slug", "title", "html", "published_at"}
--              {"kind":"attachment", "domain", "slug", "filename", "mime_type", "data_b64"}
--
-- Only what a reader may see offline goes out:
--   * a page only when is_published is true, and then its PUBLISHED copy
--     (published_title / published_html, stamped by the publish action), never the
--     live content_html, which can hold edits made after the last publish;
--   * an attachment only when its page is published and the attachment already existed
--     at that publish (created_at <= published_at).
--
-- It only reads. One REPEATABLE READ READ ONLY transaction gives the pages and the
-- attachments the same snapshot of the store; Postgres readers never block writers, so a
-- slow or failed export never holds up an edit. statement_timeout bounds a stuck read.
\set ON_ERROR_STOP 1
SET statement_timeout = '300s';
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT json_build_object(
         'kind',         'page',
         'domain',       p.domain,
         'slug',         p.slug,
         'title',        p.published_title,
         'html',         p.published_html,
         'published_at', to_char(p.published_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'))
  FROM wiki_page p
 WHERE p.domain = :'domain'
   AND p.is_published
   AND p.published_html IS NOT NULL
 ORDER BY p.slug;

SELECT json_build_object(
         'kind',      'attachment',
         'domain',    a.domain,
         'slug',      p.slug,
         'filename',  a.filename,
         'mime_type', a.mime_type,
         'data_b64',  translate(encode(a.data, 'base64'), E'\n', ''))
  FROM wiki_attachment a
  JOIN wiki_page p ON p.id = a.page_id
 WHERE p.domain = :'domain'
   AND a.domain = :'domain'
   AND p.is_published
   AND p.published_html IS NOT NULL
   AND a.created_at <= p.published_at
 ORDER BY p.slug, a.filename;

COMMIT;
