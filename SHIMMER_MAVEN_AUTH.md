# Shimmer Maven auth

This project depends on Shimmer's official Android libraries.

Some upstream artifact repositories (notably Shimmer's JFrog) can return an **HTML login page with HTTP 200** when unauthenticated.
Gradle may then cache that HTML as an `.aar`, causing build errors like:

- `zip END header not found`

To avoid this, [settings.gradle](settings.gradle) only enables Shimmer repositories when credentials are present.

## Option A: GitHub Packages (recommended)

1. Create a GitHub Personal Access Token (classic) with **read:packages** scope.
2. Set environment variables:

- `GITHUB_ACTOR` = your GitHub username
- `GITHUB_TOKEN` = the token

Then re-run Gradle.

## Option B: Shimmer JFrog credentials

If you have Shimmer JFrog credentials, set either:

- Gradle properties: `shimmer.jfrog.user` and `shimmer.jfrog.key`

or

- Env vars: `SHIMMER_JFROG_USER` and `SHIMMER_JFROG_KEY`

Then re-run Gradle.
