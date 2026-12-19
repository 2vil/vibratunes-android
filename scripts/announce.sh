#!/usr/bin/env bash
# Post a finished release to the Vibratunes Discord: the first paragraph of its notes, a link to
# the rest, and a ping for the members who opted in. A release goes to #announcements and pings
# Android Pings; a release candidate goes to #betas and pings Android Beta Pings.
#
# release.sh runs this once the release is verified complete. If that run stopped early (Ctrl-C, a
# failed build re-dispatched by hand), post it yourself once the APKs are attached:
#   scripts/announce.sh v1.2.1
#
# The webhook URLs stay out of the repo: one line each in
# ~/.config/vibratunes/discord-releases-android and ~/.config/vibratunes/discord-betas-android
# (the -android suffix keeps them apart from the desktop bot's files in the same directory).
# Without the file this does nothing, so it never posts from anyone else's machine.
#
# The ping roles below are still empty: until the Vibratunes server's Android Pings / Android Beta
# Pings role ids are filled in, posts go out without a mention.
set -euo pipefail

REPO="2vil/vibratunes-android"
TITLE="Vibratunes for Android"
RELEASE_ROLE="" # TODO: Vibratunes Discord "Android Pings" role id
BETA_ROLE=""    # TODO: Vibratunes Discord "Android Beta Pings" role id
BETA_SETTING="Settings > Updates > Beta versions"
TAG="${1:?usage: scripts/announce.sh <tag>}"

REL="$(gh release view "$TAG" --repo "$REPO" --json isPrerelease,url,body)"
if [ "$(jq -r .isPrerelease <<<"$REL")" = true ]; then
  KIND=betas ROLE="$BETA_ROLE" HEAD="$TITLE $TAG is out for testing"
  GET="Turn on $BETA_SETTING to get it in the app, or download it here"
else
  KIND=releases ROLE="$RELEASE_ROLE" HEAD="$TITLE $TAG is out"
  GET="Update from inside the app, or download it here"
fi
HOOK_FILE="${VIBRATUNES_DISCORD_HOOK_DIR:-$HOME/.config/vibratunes}/discord-$KIND-android"
[ -f "$HOOK_FILE" ] || { echo "    no $HOOK_FILE, not posting to Discord"; exit 0; }

# The notes open with an overview paragraph, so that is the post. Discord caps a message at 2000
# characters; the cut is only a guard, an overview is a few hundred.
jq --arg role "$ROLE" --arg head "$HEAD" --arg get "$GET" '
  (.body | gsub("\r"; "") | split("\n\n")[0] | .[0:1500]) as $overview
  | {content: ((if $role == "" then "" else "<@&\($role)>\n" end)
                + "**\($head)**\n\($overview)\n\n\($get): <\(.url)>"),
     allowed_mentions: {roles: (if $role == "" then [] else [$role] end)}}' <<<"$REL" \
  | curl -fsS -o /dev/null -H 'Content-Type: application/json' --data @- "$(cat "$HOOK_FILE")?wait=true"
echo "    posted $TAG to Discord (#$KIND)"
