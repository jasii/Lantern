# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

## Users
Parents and the server owner of a household, who run Lantern on their own server and build the card library for their children. Children use the player and only see what parents allow. Adults work at a desk or phone, often in short sessions, adding a book or fixing a card.

## Product Purpose
Lantern is a self-hosted children's audiobook library: web player, Audiobookshelf-compatible API, and an Android phone/TV app. Success is a parent turning audio they own into a well-named, well-illustrated card in a few minutes, and a child finding it on their shelf.

## Positioning
Self-hosted, family-controlled: curated shelves, story lock, daily limits and quiet hours per child, and cards that anyone can build from their own audio or an Audiobookshelf server.

## Operating Context
Cards are folders of tracks with a 638x1011 cover, per-track titles and 16x16 icons, plus details (title, author, category, age, language, description). Cards come from an Audiobookshelf import or an archive upload. Admin-only for now (server admin); household adults may get access later.

## Capabilities and Constraints
Server-admin only. Existing icon picker, number icons, AI art and art gallery are reused. Audio prep (ffmpeg) is server-side. Sources that borrow or fetch protected or pirated audio are out of scope.

## Brand Commitments
App name is Lantern. Existing visual system in DESIGN.md is binding.

## Evidence on Hand
Existing admin components in `frontend/src/admin/` and `frontend/src/upload/`. No user testimonials or analytics to cite.

## Product Principles
- A card should be buildable on one screen, no wizard.
- Show what will happen before it does: preview, counts, progress, cancel.
- Children's safety and parent control come before convenience.
- Plain, warm wording; no jargon.

## Accessibility & Inclusion
Body text 4.5:1 in every theme; fully keyboard operable; touch targets usable on a phone.

<!-- Inferred from the conversation and repo, not from a separate interview round. -->
