rootProject.name = "varnir-sdk"

// A standalone Gradle build inside a pnpm/turbo monorepo.
//
// It is deliberately NOT wired into turbo, and it carries no package.json, so
// pnpm's `packages/*` glob does not see it - pnpm only treats a directory as a
// workspace package when a package.json is present. That is the same
// arrangement the Python SDK uses, and it means `pnpm -r test` stays
// green for contributors with no JVM installed.
//
// Build it directly:
//   ./gradlew test   (from this folder)
