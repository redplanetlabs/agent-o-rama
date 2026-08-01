#!/bin/sh
# Frontend release build — keep in sync with .github/workflows/test.yml
# "Build frontend for UI tests" (NODE_ENV, npm ci, assets copy, shadow release :frontend).

set -e

lein deps

npm ci

# after npm ci, matching the workflows, which scope NODE_ENV to the shadow step.
# Exporting it first makes npm skip devDependencies, and the frontend build
# needs one of those to compile the CSS.
export NODE_ENV=production

rm -rf resource/public
mkdir -p resource/public
cp -r resource/assets/* resource/public

lein with-profile +ui run -m shadow.cljs.devtools.cli release :frontend
