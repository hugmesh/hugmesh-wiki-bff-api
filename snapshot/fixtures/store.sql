-- A small wiki store for the snapshot job's tests: two brands, drafts, a page edited after
-- its publish, and attachments uploaded before and after a publish. The tables follow
-- wiki-bff's Liquibase changelog (001, 002, 005, plus the published copy columns).
CREATE TABLE wiki_page (
  id               varchar(64) PRIMARY KEY,
  domain           varchar(64) NOT NULL DEFAULT 'default',
  slug             varchar(512) NOT NULL,
  title            varchar(512) NOT NULL,
  content_markdown varchar(1048576) NOT NULL,
  content_html     varchar(2097152) NOT NULL,
  author_subject   varchar(255) NOT NULL,
  version          bigint NOT NULL DEFAULT 1,
  created_at       timestamp NOT NULL DEFAULT now(),
  updated_at       timestamp NOT NULL DEFAULT now(),
  is_published     boolean NOT NULL DEFAULT false,
  published_at     timestamp,
  published_title  varchar(512),
  published_html   varchar(2097152),
  UNIQUE (domain, slug)
);
CREATE TABLE wiki_attachment (
  id         varchar(64) PRIMARY KEY,
  page_id    varchar(64) NOT NULL REFERENCES wiki_page(id) ON DELETE CASCADE,
  domain     varchar(64) NOT NULL DEFAULT 'default',
  filename   varchar(512) NOT NULL,
  mime_type  varchar(255) NOT NULL,
  data       bytea NOT NULL,
  created_at timestamp NOT NULL DEFAULT now()
);

INSERT INTO wiki_page (id, domain, slug, title, content_markdown, content_html, author_subject,
                       is_published, published_at, published_title, published_html) VALUES
  ('p1', 'mesh.example', 'getting-started', 'Getting started', 'md',
   '<p>Welcome. See <a href="/bff/wiki/pages/house-rules">the rules</a> and <img src="/bff/wiki/pages/getting-started/attachments/map.png" alt="map"></p>',
   '@system', true, '2026-12-01 10:00:00', 'Getting started',
   '<p>Welcome. See <a href="/bff/wiki/pages/house-rules">the rules</a> and <img src="/bff/wiki/pages/getting-started/attachments/map.png" alt="map"></p>'),
  -- Edited after its publish: the live copy carries text nobody published.
  ('p2', 'mesh.example', 'house-rules', 'House rules (draft rename)', 'md',
   '<p>UNPUBLISHED-EDIT</p>',
   'sub-1', true, '2026-12-02 10:00:00', 'House rules',
   '<p>Be kind.</p><script>alert(1)</script><p><a href="javascript:alert(2)">x</a> <a href="https://example.org/">ok</a></p>'),
  ('p3', 'mesh.example', 'draft-page', 'A draft', 'md', '<p>DRAFT-ONLY</p>', 'sub-1', false, NULL, NULL, NULL),
  ('p4', 'other.example', 'getting-started', 'Other brand', 'md', '<p>OTHER-BRAND</p>',
   'sub-2', true, '2026-12-01 10:00:00', 'Other brand', '<p>OTHER-BRAND</p>');

INSERT INTO wiki_attachment (id, page_id, domain, filename, mime_type, data, created_at) VALUES
  ('a1', 'p1', 'mesh.example', 'map.png', 'image/png', '\x89504e47'::bytea, '2026-12-01 09:00:00'),
  ('a2', 'p1', 'mesh.example', 'later.txt', 'text/plain', convert_to('ADDED-AFTER-PUBLISH', 'UTF8'), '2026-12-05 09:00:00'),
  ('a3', 'p3', 'mesh.example', 'draft.txt', 'text/plain', convert_to('DRAFT-ATTACHMENT', 'UTF8'), '2026-12-01 09:00:00'),
  ('a4', 'p2', 'mesh.example', '../../etc/passwd', 'text/plain', convert_to('TRAVERSAL', 'UTF8'), '2026-12-01 09:00:00');
