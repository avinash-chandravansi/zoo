#!/usr/bin/env bash
# =============================================================================
#  aurora-squid-setup.sh
#  Menu-driven installer / manager for a Squid 7.7 forward proxy that carries
#  Aurora (Cylance) agent traffic ONLY.
#
#  Supported OS : Ubuntu 26.04 LTS  -> Squid 7.7 from the Ubuntu archive (apt)
#                 Ubuntu 24.04 LTS  -> Squid 7.7 built from the official source
#                                      tarball (archive only carries 6.x)
#  Run as root  : sudo bash aurora-squid-setup.sh
#
#  What it manages
#    /etc/squid/squid.conf           proxy config (generated, do not hand-edit)
#    /etc/squid/aurora_domains.txt   destination allowlist (Aurora, Europe/euc1)
#    /etc/squid/aurora_clients.txt   source subnets allowed to use the proxy
#    /etc/squid/aurora-proxy.env     port / hostname settings
#    /etc/nftables-aurora-proxy.nft  host firewall allow rules (nftables images only)
#    /var/backups/aurora-squid/      timestamped config backups
# =============================================================================

set -o pipefail
umask 022

# ----------------------------- constants -------------------------------------
SQUID_VERSION="7.7"
SQUID_TARBALL="squid-${SQUID_VERSION}.tar.xz"
SQUID_URL="https://github.com/squid-cache/squid/releases/download/SQUID_${SQUID_VERSION//./_}/${SQUID_TARBALL}"
SQUID_SHA256="e3bd613b91b1c498ec2992276063342a85cd6edddd5521294e04f44bc055da9b"

AURORA_REGION="euc1"                       # UK tenants live in Europe Central

SQUID_DIR="/etc/squid"
CONF="${SQUID_DIR}/squid.conf"
DOMAINS_FILE="${SQUID_DIR}/aurora_domains.txt"
CLIENTS_FILE="${SQUID_DIR}/aurora_clients.txt"
SETTINGS_FILE="${SQUID_DIR}/aurora-proxy.env"
BACKUP_DIR="/var/backups/aurora-squid"
STATE_DIR="/var/lib/aurora-squid"
BUILD_DIR="/usr/local/src/aurora-squid-build"   # not /tmp: hardened images mount it noexec
SETUP_LOG="/var/log/aurora-squid-setup.log"
ACCESS_LOG="/var/log/squid/access.log"
CACHE_LOG="/var/log/squid/cache.log"
AZURE_LB_PROBE_IP="168.63.129.16"
NFT_RULES_FILE="/etc/nftables-aurora-proxy.nft"   # our nftables allow rules, loaded at boot
NFT_TAG="aurora-proxy"

# defaults (overridden by SETTINGS_FILE)
PROXY_PORT="3128"
VISIBLE_HOSTNAME=""

# Aurora endpoint sets (vendor "network prerequisites", Europe Central region)
PROTECT_DOMAINS=(
  "login-${AURORA_REGION}.cylance.com"
  "data-${AURORA_REGION}.cylance.com"
  "protect-${AURORA_REGION}.cylance.com"
  "update-${AURORA_REGION}.cylance.com"
  "venueapi-${AURORA_REGION}.cylance.com"
  "api.cylance.com"
  "download.cylance.com"
)
FOCUS_DOMAINS=(      # Aurora Focus / Optics (EDR)
  "cylance-optics-files-${AURORA_REGION}.s3.amazonaws.com"
  "opticspolicy-${AURORA_REGION}.cylance.com"
  "content-${AURORA_REGION}.cylance.com"
  "rrws-${AURORA_REGION}.cylance.com"
  "collector-${AURORA_REGION}.cylance.com"
  "scalar-api-${AURORA_REGION}.cylance.com"
  "cement-${AURORA_REGION}.cylance.com"
)
LEGACY_DOMAINS=(     # only needed by old agent versions
  "api2.cylance.com"
)
CONSOLE_DOMAINS=(    # only needed to sign in to the console THROUGH the proxy
  "cdn.cylance.com"
  "idp.cs.cylance.com"
  "api-idp.cs.arcticwolf.net"
)

# ----------------------------- ui helpers ------------------------------------
if [[ -t 1 ]]; then
  C_R=$'\e[31m'; C_G=$'\e[32m'; C_Y=$'\e[33m'; C_B=$'\e[36m'; C_W=$'\e[1m'; C_0=$'\e[0m'
else
  C_R=""; C_G=""; C_Y=""; C_B=""; C_W=""; C_0=""
fi

log()   { printf '%s %s\n' "$(date '+%F %T')" "$*" >>"$SETUP_LOG" 2>/dev/null; }
info()  { printf '%s[i]%s %s\n' "$C_B" "$C_0" "$*"; log "INFO  $*"; }
ok()    { printf '%s[ok]%s %s\n' "$C_G" "$C_0" "$*"; log "OK    $*"; }
warn()  { printf '%s[!]%s %s\n' "$C_Y" "$C_0" "$*"; log "WARN  $*"; }
err()   { printf '%s[x]%s %s\n' "$C_R" "$C_0" "$*" >&2; log "ERROR $*"; }
hr()    { printf '%s\n' "------------------------------------------------------------"; }
pause() { echo; read -rp "Press Enter to continue... " _ || true; }

confirm() {   # confirm "question" [default y|n]
  local def="${2:-n}" hint="[y/N]" ans
  [[ $def == y ]] && hint="[Y/n]"
  read -rp "$1 $hint " ans || return 1
  ans="${ans:-$def}"
  [[ $ans =~ ^[Yy] ]]
}

# ----------------------------- basics ----------------------------------------
require_root() {
  if [[ $EUID -ne 0 ]]; then
    echo "Run this script as root:  sudo bash $0" >&2
    exit 1
  fi
}

detect_os() {
  OS_ID=""; OS_VER=""; OS_NAME="unknown"
  if [[ -r /etc/os-release ]]; then
    # shellcheck disable=SC1091
    OS_ID="$(. /etc/os-release; echo "${ID:-}")"
    OS_VER="$(. /etc/os-release; echo "${VERSION_ID:-}")"
    OS_NAME="$(. /etc/os-release; echo "${PRETTY_NAME:-unknown}")"
  fi
  if [[ $OS_ID != ubuntu ]]; then
    err "This script supports Ubuntu only (found: ${OS_NAME})."
    exit 1
  fi
  case "$OS_VER" in
    24.04|26.04) : ;;
    *) warn "Tested on Ubuntu 24.04 and 26.04 only; this is ${OS_NAME}." ;;
  esac
}

have_systemd() { [[ -d /run/systemd/system ]]; }

squid_bin() { command -v squid 2>/dev/null || { [[ -x /usr/sbin/squid ]] && echo /usr/sbin/squid; }; }

squid_installed_version() {
  local b; b="$(squid_bin)" || return 1
  [[ -n $b ]] || return 1
  "$b" -v 2>/dev/null | sed -n 's/^Squid Cache: Version \([0-9][0-9.]*\).*/\1/p' | head -n1
}

load_settings() {
  if [[ -r $SETTINGS_FILE ]]; then
    local k v
    while IFS='=' read -r k v; do
      case "$k" in
        PROXY_PORT)       [[ $v =~ ^[0-9]+$ ]] && PROXY_PORT="$v" ;;
        VISIBLE_HOSTNAME) [[ $v =~ ^[A-Za-z0-9._-]+$ ]] && VISIBLE_HOSTNAME="$v" ;;
      esac
    done <"$SETTINGS_FILE"
  fi
  if [[ -z $VISIBLE_HOSTNAME ]]; then
    VISIBLE_HOSTNAME="$(hostname -f 2>/dev/null || hostname)"
    [[ $VISIBLE_HOSTNAME =~ ^[A-Za-z0-9._-]+$ ]] || VISIBLE_HOSTNAME="aurora-proxy"
  fi
}

save_settings() {
  mkdir -p "$SQUID_DIR"
  {
    echo "# Managed by aurora-squid-setup.sh"
    echo "PROXY_PORT=${PROXY_PORT}"
    echo "VISIBLE_HOSTNAME=${VISIBLE_HOSTNAME}"
  } >"$SETTINGS_FILE"
  chmod 644 "$SETTINGS_FILE"
}

# ----------------------------- validation ------------------------------------
valid_cidr() {
  local in="$1" ip mask o
  ip="${in%/*}"; mask="32"
  [[ $in == */* ]] && mask="${in#*/}"
  [[ $ip =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1
  for o in "${BASH_REMATCH[@]:1}"; do (( 10#$o <= 255 )) || return 1; done
  [[ $mask =~ ^[0-9]{1,2}$ ]] || return 1
  (( 10#$mask >= 8 && 10#$mask <= 32 )) || return 1      # refuses /0../7 (open proxy)
  return 0
}

valid_domain() {   # explicit FQDN, or .domain.tld (Squid wildcard form)
  [[ $1 =~ ^\.?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$ ]]
}

list_entries() {   # print non-comment, non-blank lines of a list file
  [[ -r $1 ]] || return 0
  sed -e 's/\r$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$1" | grep -Ev '^(#|$)' || true
}

in_list() { list_entries "$1" | grep -Fxq -- "$2"; }

# ----------------------------- service wrappers ------------------------------
svc_running() {
  if have_systemd; then systemctl is-active --quiet squid
  else local b; b="$(squid_bin)"; [[ -n $b ]] && "$b" -k check >/dev/null 2>&1
  fi
}
svc_start() {
  if have_systemd; then systemctl enable squid >/dev/null 2>&1; systemctl start squid
  else local b; b="$(squid_bin)"; "$b" --foreground -z >/dev/null 2>&1; "$b" -sYC
  fi
}
svc_stop() {
  if have_systemd; then systemctl stop squid
  else local b i; b="$(squid_bin)"; "$b" -k shutdown >/dev/null 2>&1
       for i in $(seq 1 20); do "$b" -k check >/dev/null 2>&1 || return 0; sleep 1; done; return 1
  fi
}
svc_restart() {
  if have_systemd; then systemctl enable squid >/dev/null 2>&1; systemctl restart squid
  else svc_running && svc_stop; svc_start
  fi
}
svc_reload() {
  if have_systemd; then systemctl reload squid
  else local b; b="$(squid_bin)"; "$b" -k reconfigure >/dev/null 2>&1
  fi
}
wait_for_port() {
  local i
  for i in $(seq 1 20); do
    if (exec 3<>"/dev/tcp/127.0.0.1/${PROXY_PORT}") 2>/dev/null; then return 0; fi
    sleep 1
  done
  return 1
}

# ----------------------------- install ---------------------------------------
apt_quiet() { DEBIAN_FRONTEND=noninteractive apt-get -y -o Dpkg::Use-Pty=0 "$@" >>"$SETUP_LOG" 2>&1; }

install_squid() {
  hr; echo "${C_W}Install Squid ${SQUID_VERSION}${C_0}"; hr
  local cur cand cand_up choice
  cur="$(squid_installed_version || true)"
  if [[ $cur == "$SQUID_VERSION" ]]; then
    ok "Squid ${cur} is already installed - nothing to do."
    return 0
  elif [[ -n $cur ]]; then
    warn "Squid ${cur} is installed, target is ${SQUID_VERSION}."
    confirm "Replace it with ${SQUID_VERSION}?" n || return 1
  fi

  info "Refreshing package index..."
  apt_quiet update || { err "apt-get update failed (see ${SETUP_LOG}). Check outbound access to the Ubuntu archive."; return 1; }

  cand="$(apt-cache policy squid 2>/dev/null | awk '/Candidate:/{print $2}')"
  cand_up="${cand#*:}"; cand_up="${cand_up%%[-+~]*}"
  info "Ubuntu archive offers squid: ${cand:-none}"

  if [[ $cand_up == "$SQUID_VERSION" ]]; then
    info "Installing squid ${cand} from the Ubuntu archive..."
    apt_quiet install squid curl ca-certificates || { err "apt install failed (see ${SETUP_LOG})."; return 1; }
    echo "apt" >"${STATE_DIR}/install-method"
  else
    echo
    echo "The archive does not carry Squid ${SQUID_VERSION} for ${OS_NAME}."
    echo "  1) Build Squid ${SQUID_VERSION} from the official source tarball (exact match)"
    [[ -n $cand && $cand != "(none)" ]] && echo "  2) Install the packaged version instead (${cand})"
    echo "  0) Cancel"
    read -rp "Choice [1]: " choice || return 1
    case "${choice:-1}" in
      1) build_from_source || return 1 ;;
      2) [[ -n $cand && $cand != "(none)" ]] || { err "No packaged version available."; return 1; }
         apt_quiet install squid curl ca-certificates || { err "apt install failed."; return 1; }
         echo "apt" >"${STATE_DIR}/install-method" ;;
      *) warn "Cancelled."; return 1 ;;
    esac
  fi

  cur="$(squid_installed_version || true)"
  if [[ -z $cur ]]; then err "Squid binary not found after install."; return 1; fi
  ok "Installed: Squid ${cur}"
  [[ $cur == "$SQUID_VERSION" ]] || warn "Installed version is ${cur}, not ${SQUID_VERSION}."
  return 0
}

build_from_source() {
  local jobs tarball="${BUILD_DIR}/${SQUID_TARBALL}" src="${BUILD_DIR}/squid-${SQUID_VERSION}" sum
  info "Source build of Squid ${SQUID_VERSION}. This takes roughly 10-30 minutes."

  if svc_running 2>/dev/null; then svc_stop || true; fi
  if dpkg -s squid >/dev/null 2>&1; then
    info "Removing the packaged squid first..."
    apt_quiet remove squid squid-common || { err "Could not remove packaged squid."; return 1; }
  fi

  mkdir -p "$BUILD_DIR" "$STATE_DIR"
  dpkg-query -W -f='${binary:Package}\n' | sort -u >"${STATE_DIR}/pkgs-before.list"
  info "Installing build tools..."
  apt_quiet install build-essential pkg-config libcap-dev libsystemd-dev xz-utils curl ca-certificates logrotate ||
    { err "Could not install build dependencies (see ${SETUP_LOG})."; return 1; }
  dpkg-query -W -f='${binary:Package}\n' | sort -u >"${STATE_DIR}/pkgs-after.list"
  comm -13 "${STATE_DIR}/pkgs-before.list" "${STATE_DIR}/pkgs-after.list" >>"${STATE_DIR}/build-packages.list"
  sort -u -o "${STATE_DIR}/build-packages.list" "${STATE_DIR}/build-packages.list"

  if [[ ! -s $tarball ]] || ! echo "${SQUID_SHA256}  ${tarball}" | sha256sum -c --status 2>/dev/null; then
    info "Downloading ${SQUID_URL}"
    curl -fsSL --retry 3 --connect-timeout 20 -o "$tarball" "$SQUID_URL" ||
      { err "Download failed. The VM needs HTTPS access to github.com (or copy ${SQUID_TARBALL} into ${BUILD_DIR}/ and re-run)."; return 1; }
  fi
  sum="$(sha256sum "$tarball" | awk '{print $1}')"
  if [[ $sum != "$SQUID_SHA256" ]]; then
    err "Checksum mismatch for ${SQUID_TARBALL} - refusing to build."
    err "  expected ${SQUID_SHA256}"
    err "  got      ${sum}"
    rm -f "$tarball"
    return 1
  fi
  ok "Tarball checksum verified (SHA256)."

  rm -rf "$src"
  tar -xf "$tarball" -C "$BUILD_DIR" || { err "Could not extract tarball."; return 1; }

  info "Configuring (log: ${BUILD_DIR}/configure.log)..."
  local cfg_opts=(
    --prefix=/usr
    --sysconfdir=/etc/squid
    --localstatedir=/var
    --libexecdir=/usr/lib/squid
    --datadir=/usr/share/squid
    --mandir=/usr/share/man
    --with-logdir=/var/log/squid
    --with-pidfile=/run/squid.pid
    --with-swapdir=/var/spool/squid
    --with-default-user=proxy
    --with-systemd
    --with-cap
    --without-gnutls
    --without-openssl
    --without-nettle
    --without-mit-krb5
    --without-heimdal-krb5
    --without-ldap
    --without-tdb
    --without-netfilter-conntrack
    --disable-auth
    --disable-external-acl-helpers
    --disable-url-rewrite-helpers
    --disable-storeid-rewrite-helpers
    --disable-security-cert-validators
    --disable-security-cert-generators
    --enable-log-daemon-helpers=file
    --disable-icap-client
    --disable-wccp
    --disable-wccpv2
    --disable-snmp
    --disable-htcp
    --disable-eui
    --disable-arch-native
    --disable-strict-error-checking
    --disable-dependency-tracking
  )
  ( cd "$src" && ./configure "${cfg_opts[@]}" >"${BUILD_DIR}/configure.log" 2>&1 ) ||
    { err "configure failed - see ${BUILD_DIR}/configure.log"; return 1; }

  jobs="$(nproc 2>/dev/null || echo 1)"
  info "Compiling with ${jobs} job(s) (log: ${BUILD_DIR}/make.log)... please wait."
  ( cd "$src" && make -j"$jobs" >"${BUILD_DIR}/make.log" 2>&1 ) ||
    { err "make failed - see ${BUILD_DIR}/make.log"; return 1; }

  # keep an existing config out of harm's way during 'make install'
  [[ -f $CONF ]] && cp -a "$CONF" "${CONF}.pre-install.$$"
  info "Installing..."
  ( cd "$src" && make install >"${BUILD_DIR}/install.log" 2>&1 ) ||
    { err "make install failed - see ${BUILD_DIR}/install.log"; return 1; }
  [[ -f ${CONF}.pre-install.$$ ]] && mv -f "${CONF}.pre-install.$$" "$CONF"
  strip --strip-unneeded /usr/sbin/squid /usr/lib/squid/* >/dev/null 2>&1 || true

  getent group proxy  >/dev/null || groupadd --system proxy
  getent passwd proxy >/dev/null || useradd --system --gid proxy --home-dir /var/spool/squid --shell /usr/sbin/nologin proxy
  install -d -o proxy -g proxy -m 750 /var/log/squid /var/spool/squid

  cat >/etc/systemd/system/squid.service <<'UNIT'
[Unit]
Description=Squid Web Proxy Server (Aurora proxy)
Documentation=man:squid(8)
After=local-fs.target network.target network-online.target nss-lookup.target
Wants=network-online.target

[Service]
Type=notify
PIDFile=/run/squid.pid
Group=proxy
RuntimeDirectory=squid
RuntimeDirectoryMode=0775
ExecStartPre=/usr/sbin/squid --foreground -z
ExecStart=/usr/sbin/squid --foreground -sYC
ExecReload=/bin/kill -HUP $MAINPID
KillMode=mixed
NotifyAccess=all
Restart=on-failure
RestartSec=5
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
UNIT

  cat >/etc/logrotate.d/squid <<'ROT'
/var/log/squid/*.log {
	daily
	compress
	delaycompress
	rotate 30
	missingok
	nocreate
	sharedscripts
	postrotate
		test ! -e /run/squid.pid || test ! -x /usr/sbin/squid || /usr/sbin/squid -k rotate
	endscript
}
ROT

  have_systemd && systemctl daemon-reload
  echo "source" >"${STATE_DIR}/install-method"
  ok "Squid ${SQUID_VERSION} built and installed from source."
  echo
  if confirm "Remove the compiler/build packages now (recommended on a hardened server)?" y; then
    purge_build_packages
  else
    info "You can do this later from the menu (Maintenance)."
  fi
  return 0
}

purge_build_packages() {
  local list="${STATE_DIR}/build-packages.list" keep purge=() p f rp owner
  if [[ ! -s $list ]]; then info "No build packages recorded - nothing to remove."; return 0; fi

  # never remove packages that own a library squid is linked against, or tools we use
  keep=" curl ca-certificates xz-utils logrotate "
  while read -r f; do
    [[ -e $f ]] || continue
    rp="$(readlink -f "$f")"
    owner="$(dpkg -S "$rp" 2>/dev/null | head -n1 | cut -d: -f1)"
    [[ -z $owner ]] && owner="$(dpkg -S "$f" 2>/dev/null | head -n1 | cut -d: -f1)"
    [[ -n $owner ]] && keep+="${owner} "
  done < <(ldd /usr/sbin/squid /usr/lib/squid/* 2>/dev/null | awk '/=> \//{print $3}' | sort -u)

  while read -r p; do
    [[ -z $p ]] && continue
    [[ $keep == *" ${p%%:*} "* ]] && continue
    dpkg -s "$p" >/dev/null 2>&1 && purge+=("$p")
  done <"$list"

  if (( ${#purge[@]} == 0 )); then info "Nothing to remove."; : >"$list"; return 0; fi
  info "Removing ${#purge[@]} build package(s)..."
  if apt_quiet purge "${purge[@]}"; then
    if ldd /usr/sbin/squid 2>/dev/null | grep -q 'not found' || ! /usr/sbin/squid -v >/dev/null 2>&1; then
      warn "Squid lost a runtime library - reinstalling the removed packages."
      apt_quiet install "${purge[@]}"
    else
      : >"$list"
      rm -rf "${BUILD_DIR}/squid-${SQUID_VERSION}"
      ok "Build packages and source tree removed."
    fi
  else
    warn "Could not remove build packages (see ${SETUP_LOG})."
  fi
}

# ----------------------------- lists -----------------------------------------
write_default_domains() {
  mkdir -p "$SQUID_DIR"
  {
    echo "# Aurora (Cylance) destination allowlist - region: Europe Central (${AURORA_REGION})"
    echo "# Managed by aurora-squid-setup.sh. One host per line, no wildcards (*)."
    echo "# Aurora Protect agent"
    printf '%s\n' "${PROTECT_DOMAINS[@]}"
  } >"$DOMAINS_FILE"
  chmod 644 "$DOMAINS_FILE"
}

WILDCARD_ENTRY=".cylance.com"     # Squid wildcard syntax: leading dot ("*." is NOT understood)

covered() {       # covered HOST -> 0 if HOST is listed, or matched by a wildcard entry
  local h="$1" e
  in_list "$DOMAINS_FILE" "$h" && return 0
  while read -r e; do
    [[ $e == .* ]] || continue
    [[ $h == *"$e" || $h == "${e#.}" ]] && return 0
  done < <(list_entries "$DOMAINS_FILE")
  return 1
}

set_enabled() {   # set_enabled NAME -> 0 if every domain of the set is allowed
  local -n _arr="$1"; local d
  for d in "${_arr[@]}"; do covered "$d" || return 1; done
  return 0
}

wildcard_on() { in_list "$DOMAINS_FILE" "$WILDCARD_ENTRY"; }

toggle_wildcard() {
  local e tmp; tmp="$(mktemp)"
  cp -a "$DOMAINS_FILE" "${DOMAINS_FILE}.undo"
  if wildcard_on; then
    # back to exact hosts: keep non-cylance entries, restore the Aurora Protect set
    list_entries "$DOMAINS_FILE" | grep -Fxv -- "$WILDCARD_ENTRY" >"$tmp" || true
    write_default_domains
    while read -r e; do [[ -n $e ]] && { in_list "$DOMAINS_FILE" "$e" || echo "$e" >>"$DOMAINS_FILE"; }; done <"$tmp"
    info "Wildcard removed - exact Aurora Protect hosts restored."
    warn "Focus / legacy / console hosts under cylance.com are off again; re-enable them here if needed."
  else
    # drop every entry the wildcard covers (Squid ignores overlaps), then add it
    while read -r e; do
      [[ -z $e ]] && continue
      [[ $e == *"$WILDCARD_ENTRY" || $e == "${WILDCARD_ENTRY#.}" ]] && continue
      echo "$e" >>"$tmp"
    done < <(list_entries "$DOMAINS_FILE")
    {
      echo "# Aurora (Cylance) destination allowlist - WILDCARD mode"
      echo "# Managed by aurora-squid-setup.sh."
      echo "# ${WILDCARD_ENTRY} matches every host under cylance.com, in every region."
      echo "$WILDCARD_ENTRY"
      cat "$tmp"
    } >"$DOMAINS_FILE"
    info "Wildcard ${WILDCARD_ENTRY} enabled."
  fi
  rm -f "$tmp"
  apply_or_undo "$DOMAINS_FILE"
}

toggle_set() {    # toggle_set ARRAYNAME "label"
  local -n _arr="$1"; local label="$2" d
  cp -a "$DOMAINS_FILE" "${DOMAINS_FILE}.undo"
  if set_enabled "$1"; then
    for d in "${_arr[@]}"; do remove_line "$DOMAINS_FILE" "$d"; done
    remove_line "$DOMAINS_FILE" "# ${label}"
    info "${label}: removed."
  else
    echo "# ${label}" >>"$DOMAINS_FILE"
    for d in "${_arr[@]}"; do covered "$d" || echo "$d" >>"$DOMAINS_FILE"; done
    info "${label}: added."
  fi
  apply_or_undo "$DOMAINS_FILE"
}

remove_line() {   # remove exact line from file
  local tmp; tmp="$(mktemp)"
  grep -Fxv -- "$2" "$1" >"$tmp" || true
  cat "$tmp" >"$1"; rm -f "$tmp"
}

apply_or_undo() { # validate after a list edit; roll the file back if Squid rejects it
  local f="$1"
  [[ -f $CONF ]] && grep -q 'aurora-squid-setup' "$CONF" || { rm -f "${f}.undo"; return 0; }
  if parse_config quiet; then
    rm -f "${f}.undo"
    if svc_running; then svc_reload && ok "Squid reloaded - change is live."; else info "Squid is not running; change applies at next start."; fi
  else
    err "Squid rejected the change - rolled back."
    [[ -f ${f}.undo ]] && mv -f "${f}.undo" "$f"
    return 1
  fi
}

domain_overlap() {  # prints the first existing entry that overlaps $1; returns 1 if none
  local new="$1" e
  while read -r e; do
    [[ -z $e ]] && continue
    if [[ $new == .* ]]; then
      if [[ $e == *"$new" || $e == "${new#.}" ]]; then echo "$e"; return 0; fi
    fi
    if [[ $e == .* ]]; then
      if [[ $new == *"$e" || $new == "${e#.}" ]]; then echo "$e"; return 0; fi
    fi
  done < <(list_entries "$DOMAINS_FILE")
  return 1
}

menu_domains() {
  local c d overlap
  while true; do
    clear 2>/dev/null; hr; echo "${C_W}Aurora destination allowlist${C_0}  (${DOMAINS_FILE})"; hr
    if [[ -f $DOMAINS_FILE ]]; then list_entries "$DOMAINS_FILE" | nl -w3 -s'  '; else echo "  (not created yet)"; fi
    hr
    echo "  1) Add a domain"
    echo "  2) Remove a domain"
    printf '  3) Toggle Aurora Focus / Optics endpoints      [%s]\n' "$(set_enabled FOCUS_DOMAINS   && echo ON || echo off)"
    printf '  4) Toggle legacy agent endpoint (api2)         [%s]\n' "$(set_enabled LEGACY_DOMAINS  && echo ON || echo off)"
    printf '  5) Toggle console sign-in endpoints            [%s]\n' "$(set_enabled CONSOLE_DOMAINS && echo ON || echo off)"
    echo "  6) Reset to default (Aurora Protect, ${AURORA_REGION})"
    printf '  7) Toggle wildcard for all of cylance.com      [%s]\n' "$(wildcard_on && echo ON || echo off)"
    echo "  0) Back"
    read -rp "Choice: " c || return
    [[ -f $DOMAINS_FILE ]] || write_default_domains
    case "$c" in
      1) read -rp "Domain to allow (e.g. host.cylance.com): " d || continue
         d="$(echo "$d" | tr 'A-Z' 'a-z' | tr -d '[:space:]')"
         if [[ $d == *"*"* ]]; then err "No '*' wildcards. Enter the exact host name."; pause; continue; fi
         if ! valid_domain "$d"; then err "Not a valid host name: ${d}"; pause; continue; fi
         if [[ $d == .* ]]; then
           warn "A leading dot allows EVERY sub-domain of ${d#.}."
           confirm "Really add a wildcard entry?" n || continue
         fi
         if in_list "$DOMAINS_FILE" "$d"; then info "Already in the list."; pause; continue; fi
         if overlap="$(domain_overlap "$d")"; then
           err "Overlaps an existing entry (${overlap}). Squid ignores overlapping entries - remove that one first."
           pause; continue
         fi
         cp -a "$DOMAINS_FILE" "${DOMAINS_FILE}.undo"; echo "$d" >>"$DOMAINS_FILE"
         apply_or_undo "$DOMAINS_FILE" && ok "Added ${d}"; pause ;;
      2) read -rp "Domain to remove (exact name): " d || continue
         d="$(echo "$d" | tr 'A-Z' 'a-z' | tr -d '[:space:]')"
         if ! in_list "$DOMAINS_FILE" "$d"; then err "Not in the list: ${d}"; pause; continue; fi
         if [[ $(list_entries "$DOMAINS_FILE" | wc -l) -le 1 ]]; then err "The list cannot be empty."; pause; continue; fi
         cp -a "$DOMAINS_FILE" "${DOMAINS_FILE}.undo"; remove_line "$DOMAINS_FILE" "$d"
         apply_or_undo "$DOMAINS_FILE" && ok "Removed ${d}"; pause ;;
      3) toggle_set FOCUS_DOMAINS   "Aurora Focus / Optics"; pause ;;
      4) toggle_set LEGACY_DOMAINS  "Legacy agents"; pause ;;
      5) toggle_set CONSOLE_DOMAINS "Console sign-in"; pause ;;
      6) confirm "Replace the list with the default Aurora Protect set?" n || continue
         cp -a "$DOMAINS_FILE" "${DOMAINS_FILE}.undo"; write_default_domains
         apply_or_undo "$DOMAINS_FILE" && ok "Reset to default."; pause ;;
      7) if ! wildcard_on; then
           warn "This allows every host under cylance.com, including other regions and other tenants."
           confirm "Switch the allowlist to the ${WILDCARD_ENTRY} wildcard?" n || continue
         fi
         toggle_wildcard; pause ;;
      0|"") return ;;
    esac
  done
}

prompt_clients() {  # interactive entry of source subnets; writes CLIENTS_FILE
  local line c added=0 tmp; tmp="$(mktemp)"
  echo "Enter the OT client subnets that may use this proxy (CIDR, e.g. 10.126.1.0/24)."
  echo "One per line or space/comma separated. Blank line to finish."
  while true; do
    read -rp "  subnet> " line || break
    [[ -z ${line//[[:space:],]/} ]] && { (( added > 0 )) && break; warn "At least one subnet is required."; continue; }
    for c in ${line//,/ }; do
      if valid_cidr "$c"; then
        grep -Fxq -- "$c" "$tmp" || { echo "$c" >>"$tmp"; added=$((added+1)); }
      else
        err "Skipped '${c}' - not a valid IPv4 CIDR (prefix /8 to /32)."
      fi
    done
  done
  if (( added == 0 )); then rm -f "$tmp"; return 1; fi
  {
    echo "# Source subnets allowed to use the Aurora proxy"
    echo "# Managed by aurora-squid-setup.sh. One IPv4 CIDR per line."
    cat "$tmp"
  } >"$CLIENTS_FILE"
  chmod 644 "$CLIENTS_FILE"; rm -f "$tmp"
  return 0
}

menu_clients() {
  local c n
  while true; do
    clear 2>/dev/null; hr; echo "${C_W}Allowed client subnets${C_0}  (${CLIENTS_FILE})"; hr
    if [[ -f $CLIENTS_FILE ]]; then list_entries "$CLIENTS_FILE" | nl -w3 -s'  '; else echo "  (not created yet)"; fi
    hr
    echo "  1) Add a subnet"
    echo "  2) Remove a subnet"
    echo "  3) Re-enter the whole list"
    echo "  0) Back"
    read -rp "Choice: " c || return
    case "$c" in
      1) read -rp "Subnet to allow (CIDR): " n || continue
         n="$(echo "$n" | tr -d '[:space:]')"
         if ! valid_cidr "$n"; then err "Not a valid IPv4 CIDR (prefix /8 to /32): ${n}"; pause; continue; fi
         [[ -f $CLIENTS_FILE ]] || echo "# Source subnets allowed to use the Aurora proxy" >"$CLIENTS_FILE"
         if in_list "$CLIENTS_FILE" "$n"; then info "Already in the list."; pause; continue; fi
         cp -a "$CLIENTS_FILE" "${CLIENTS_FILE}.undo"; echo "$n" >>"$CLIENTS_FILE"
         apply_or_undo "$CLIENTS_FILE" && ok "Added ${n}. Remember the host firewall (main menu 6)."; pause ;;
      2) read -rp "Subnet to remove (exact): " n || continue
         n="$(echo "$n" | tr -d '[:space:]')"
         if ! in_list "$CLIENTS_FILE" "$n"; then err "Not in the list: ${n}"; pause; continue; fi
         if [[ $(list_entries "$CLIENTS_FILE" | wc -l) -le 1 ]]; then err "The list cannot be empty."; pause; continue; fi
         cp -a "$CLIENTS_FILE" "${CLIENTS_FILE}.undo"; remove_line "$CLIENTS_FILE" "$n"
         apply_or_undo "$CLIENTS_FILE" && ok "Removed ${n}"; pause ;;
      3) [[ -f $CLIENTS_FILE ]] && cp -a "$CLIENTS_FILE" "${CLIENTS_FILE}.undo"
         if prompt_clients; then apply_or_undo "$CLIENTS_FILE"; else warn "List unchanged."; rm -f "${CLIENTS_FILE}.undo"; fi; pause ;;
      0|"") return ;;
    esac
  done
}

# ----------------------------- squid.conf ------------------------------------
parse_config() {  # parse_config [quiet]
  local b out rc
  b="$(squid_bin)"; [[ -n $b ]] || { err "Squid is not installed."; return 1; }
  out="$("$b" -k parse -f "$CONF" 2>&1)"; rc=$?
  if (( rc != 0 )) || grep -Eq '(FATAL|ERROR):' <<<"$out"; then
    err "squid -k parse reported problems:"
    grep -E '(FATAL|ERROR|WARNING):' <<<"$out" | sed 's/^/     /' >&2
    return 1
  fi
  if grep -q 'WARNING:' <<<"$out"; then
    warn "squid -k parse warnings:"; grep 'WARNING:' <<<"$out" | sed 's/^/     /'
  fi
  [[ ${1:-} == quiet ]] || ok "Configuration syntax is valid."
  return 0
}

generate_config() {
  cat <<EOF
# =============================================================================
#  Squid ${SQUID_VERSION} - Aurora (Cylance) agent proxy
#  Generated by aurora-squid-setup.sh on $(date '+%F %T')
#  Do not edit by hand: use the script menu, it validates and reloads for you.
#  Forward proxy, HTTPS tunnels (CONNECT :443) only. No TLS inspection, no cache.
# =============================================================================

# ---- listener ---------------------------------------------------------------
http_port ${PROXY_PORT}
visible_hostname ${VISIBLE_HOSTNAME}

# ---- who and where ----------------------------------------------------------
acl aurora_clients src "${CLIENTS_FILE}"
acl aurora_domains dstdomain "${DOMAINS_FILE}"
acl SSL_ports port 443
acl hasRequest has request

# ---- access rules (first match wins) ----------------------------------------
http_access allow localhost manager
http_access deny manager
http_access deny !SSL_ports
http_access deny !CONNECT
http_access deny to_localhost
http_access deny to_linklocal
http_access allow aurora_clients aurora_domains
http_access allow localhost aurora_domains
http_access deny all

# ---- no caching, minimal disclosure -----------------------------------------
cache deny all
forwarded_for delete
httpd_suppress_version_string on

# ---- logging (load-balancer TCP probes are not logged) ----------------------
access_log daemon:${ACCESS_LOG} combined hasRequest
cache_log ${CACHE_LOG}
logfile_rotate 0
coredump_dir /var/spool/squid

# ---- behaviour --------------------------------------------------------------
shutdown_lifetime 5 seconds
EOF
}

write_config() {
  hr; echo "${C_W}Write proxy configuration${C_0}"; hr
  [[ -n $(squid_bin) ]] || { err "Install Squid first (menu 2)."; return 1; }
  [[ -f $DOMAINS_FILE ]] || { write_default_domains; info "Created default Aurora allowlist."; }
  if [[ ! -f $CLIENTS_FILE ]] || [[ -z $(list_entries "$CLIENTS_FILE") ]]; then
    prompt_clients || { err "No client subnets given - configuration not written."; return 1; }
  fi
  local had_conf=0 keep="${CONF}.rollback.$$"
  if [[ -f $CONF ]]; then
    had_conf=1; cp -a "$CONF" "$keep"
    grep -q 'aurora-squid-setup' "$CONF" || { cp -a "$CONF" "${CONF}.original"; info "Previous config kept as ${CONF}.original"; }
  fi
  save_settings
  generate_config >"$CONF"
  chown root:root "$CONF" 2>/dev/null; chmod 644 "$CONF"
  if parse_config; then
    rm -f "$keep"
    ok "Wrote ${CONF}"
    return 0
  fi
  err "New configuration failed validation - restoring the previous one."
  if (( had_conf )); then mv -f "$keep" "$CONF"; else rm -f "$CONF"; fi
  return 1
}

change_settings() {
  local p h
  hr; echo "${C_W}Listener settings${C_0}"; hr
  read -rp "Proxy port [${PROXY_PORT}]: " p || return 1
  p="${p:-$PROXY_PORT}"
  if ! [[ $p =~ ^[0-9]+$ ]] || (( p < 1024 || p > 65535 )); then err "Port must be 1024-65535."; return 1; fi
  read -rp "Visible hostname [${VISIBLE_HOSTNAME}]: " h || return 1
  h="${h:-$VISIBLE_HOSTNAME}"
  if ! [[ $h =~ ^[A-Za-z0-9._-]+$ ]]; then err "Hostname may contain letters, digits, dot, dash, underscore."; return 1; fi
  PROXY_PORT="$p"; VISIBLE_HOSTNAME="$h"
  return 0
}

# ----------------------------- host firewall ---------------------------------
nft_input_chain() {   # prints "family table chain" of the first default-drop input chain
  nft list ruleset 2>/dev/null | awk '$1=="table"{fam=$2;tbl=$3} $1=="chain"{ch=$2} /hook input/ && /policy drop/{print fam,tbl,ch; exit}'
}

nft_boot_file() {     # file the nftables service loads at boot; empty if the service is not enabled
  local f
  have_systemd || return 1
  systemctl is-enabled nftables >/dev/null 2>&1 || return 1
  f="$(systemctl cat nftables 2>/dev/null | sed -n 's/^ExecStart=.* -f \([^ ]*\).*/\1/p' | head -n1)"
  f="${f:-/etc/nftables.conf}"
  [[ -f $f ]] && echo "$f"
}

nft_rules_live() {    # number of our rules currently loaded in the kernel
  nft list ruleset 2>/dev/null | grep -c "comment \"${NFT_TAG}\""
}

configure_nftables() {  # configure_nftables FAMILY TABLE CHAIN  -> open the proxy port now and at every boot
  local fam="$1" tbl="$2" ch="$3" c h n=0 lb=0 boot tmp
  info "nftables default-drop firewall found (${fam} ${tbl} ${ch}) - adding allow rules for TCP ${PROXY_PORT}."
  if confirm "Will this VM sit behind an Azure Load Balancer (allow health probe ${AZURE_LB_PROBE_IP})?" y; then lb=1; fi

  # build the rule file from the client list
  tmp="$(mktemp)"
  echo "# ${NFT_TAG} rules - generated by aurora-squid-setup.sh (menu 6), do not hand-edit" >"$tmp"
  while read -r c; do
    [[ -z $c ]] && continue
    echo "insert rule ${fam} ${tbl} ${ch} ip saddr ${c} tcp dport ${PROXY_PORT} accept comment \"${NFT_TAG}\"" >>"$tmp"
    n=$((n+1))
  done < <(list_entries "$CLIENTS_FILE")
  if (( lb )); then
    echo "insert rule ${fam} ${tbl} ${ch} ip saddr ${AZURE_LB_PROBE_IP} tcp dport ${PROXY_PORT} accept comment \"${NFT_TAG}\"" >>"$tmp"
  fi

  # replace our earlier live rules (found by their comment), then load the new set
  while read -r h; do
    [[ -n $h ]] && nft delete rule "$fam" "$tbl" "$ch" handle "$h" >>"$SETUP_LOG" 2>&1
  done < <(nft -a list chain "$fam" "$tbl" "$ch" 2>/dev/null | sed -n "s/.*comment \"${NFT_TAG}\".*# handle \([0-9][0-9]*\)\$/\1/p")
  if ! nft -f "$tmp" >>"$SETUP_LOG" 2>&1; then
    err "nftables rejected the rules - see ${SETUP_LOG}. Nothing was saved."
    rm -f "$tmp"; return 1
  fi
  install -m 600 -o root -g root "$tmp" "$NFT_RULES_FILE"; rm -f "$tmp"
  ok "${n} client rule(s)$( (( lb )) && echo ' + Azure LB probe' ) active now."

  # make them survive a reboot: include our file from the file the nftables service loads
  boot="$(nft_boot_file)"
  if [[ -z $boot ]]; then
    warn "The nftables service is not enabled, so I cannot tell what loads the firewall at boot."
    warn "The rules work now but may be lost on restart. They are saved in ${NFT_RULES_FILE};"
    warn "load that file from whatever sets up the firewall at boot:  nft -f ${NFT_RULES_FILE}"
    return 1
  fi
  if ! grep -Fq "include \"${NFT_RULES_FILE}\"" "$boot"; then
    cp -a "$boot" "${boot}.pre-aurora"
    printf '\n# Aurora proxy allow rules (aurora-squid-setup.sh)\ninclude "%s"\n' "$NFT_RULES_FILE" >>"$boot"
    if ! nft -c -f "$boot" >>"$SETUP_LOG" 2>&1; then
      cp -a "${boot}.pre-aurora" "$boot"
      err "${boot} did not validate with the rules included, so it was restored unchanged."
      warn "The rules work now but will be lost on restart - see ${SETUP_LOG}."
      return 1
    fi
    info "Added an include line to ${boot} (original kept as ${boot}.pre-aurora)."
  elif ! nft -c -f "$boot" >>"$SETUP_LOG" 2>&1; then
    err "${boot} no longer validates - see ${SETUP_LOG}. Fix it before the next restart."
    return 1
  fi
  ok "Rules are persistent: loaded from ${boot} at every boot."
  echo; nft list chain "$fam" "$tbl" "$ch" 2>/dev/null | grep "$NFT_TAG" || true
  return 0
}

configure_firewall() {
  hr; echo "${C_W}Host firewall${C_0}"; hr
  local c n=0
  if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q '^Status: active'; then
    info "ufw is active - adding allow rules for TCP ${PROXY_PORT}."
    while read -r c; do
      [[ -z $c ]] && continue
      ufw allow proto tcp from "$c" to any port "$PROXY_PORT" comment 'aurora-proxy clients' >>"$SETUP_LOG" 2>&1 &&
        n=$((n+1)) || warn "ufw rule failed for ${c}"
    done < <(list_entries "$CLIENTS_FILE")
    ok "${n} client rule(s) in place."
    if confirm "Will this VM sit behind an Azure Load Balancer (allow health probe ${AZURE_LB_PROBE_IP})?" y; then
      ufw allow proto tcp from "$AZURE_LB_PROBE_IP" to any port "$PROXY_PORT" comment 'azure lb probe' >>"$SETUP_LOG" 2>&1 &&
        ok "Azure LB probe allowed." || warn "Could not add the LB probe rule."
    fi
    echo; ufw status numbered 2>/dev/null | grep -E "${PROXY_PORT}|Status" || true
    return 0
  fi

  local drop=0 nchain=""
  if command -v nft >/dev/null 2>&1; then nchain="$(nft_input_chain)"; fi
  if [[ -n $nchain ]]; then
    # shellcheck disable=SC2086
    configure_nftables $nchain
    return $?
  fi
  if command -v iptables >/dev/null 2>&1 && iptables -S INPUT 2>/dev/null | grep -q -- '-P INPUT DROP'; then drop=1; fi
  if (( drop )); then
    warn "A default-drop host firewall is active but it is not managed by ufw."
    warn "Add these rules by hand (iptables) or the agents cannot connect:"
    while read -r c; do [[ -n $c ]] && echo "     allow tcp from ${c} to port ${PROXY_PORT}"; done < <(list_entries "$CLIENTS_FILE")
    echo "     allow tcp from ${AZURE_LB_PROBE_IP} to port ${PROXY_PORT}   (Azure LB health probe)"
    return 1
  fi
  info "No active host firewall found (ufw inactive, no default-drop policy) - nothing to open."
  info "Access is still limited by the Squid client list and by your NSG."
  return 0
}

# ----------------------------- tests -----------------------------------------
connect_code() {  # connect_code URL -> proxy's answer to CONNECT (200 ok, 403 denied, 503 unreachable)
  curl -s -o /dev/null -m 15 --connect-timeout 8 -x "http://127.0.0.1:${PROXY_PORT}" -w '%{http_connect}' "$1" 2>/dev/null
}

run_tests() {
  hr; echo "${C_W}Validate and test${C_0}"; hr
  local fail=0 d code b
  b="$(squid_bin)"
  [[ -n $b ]] || { err "Squid is not installed."; return 1; }
  command -v curl >/dev/null 2>&1 || { err "curl is required for the tests (apt-get install curl)."; return 1; }

  printf '%-52s' "Squid version is ${SQUID_VERSION}"
  if [[ $(squid_installed_version) == "$SQUID_VERSION" ]]; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0} ($(squid_installed_version))"; fail=1; fi

  printf '%-52s' "Configuration parses cleanly"
  if parse_config quiet >/dev/null 2>&1; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0}"; fail=1; fi

  printf '%-52s' "Service is running"
  if svc_running; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0}"; fail=1; fi

  printf '%-52s' "Listening on TCP ${PROXY_PORT}"
  if wait_for_port; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0}"; fail=1; echo; err "Proxy is not listening - skipping traffic tests."; return 1; fi

  echo; echo "Allowed destinations (expect tunnel = 200):"
  while read -r d; do
    [[ -z $d ]] && continue
    [[ $d == .* ]] && continue
    code="$(connect_code "https://${d}/")"
    printf '  %-50s' "$d"
    case "$code" in
      200) echo "${C_G}PASS${C_0}" ;;
      403) echo "${C_R}FAIL${C_0} (denied by proxy)"; fail=1 ;;
      503|502|504) echo "${C_R}FAIL${C_0} (${code}: proxy could not reach it - check DNS / Azure Firewall rule)"; fail=1 ;;
      *)   echo "${C_R}FAIL${C_0} (code ${code:-none})"; fail=1 ;;
    esac
  done < <( { list_entries "$DOMAINS_FILE"; wildcard_on && printf '%s\n' "${PROTECT_DOMAINS[@]}"; } | awk '!seen[$0]++' )

  echo; echo "Blocked traffic (expect 403):"
  code="$(connect_code "https://www.example.com/")"
  printf '  %-50s' "HTTPS to a non-Aurora site"
  if [[ $code == 403 ]]; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0} (code ${code:-none})"; fail=1; fi
  code="$(curl -s -o /dev/null -m 15 -x "http://127.0.0.1:${PROXY_PORT}" -w '%{http_code}' "http://www.example.com/" 2>/dev/null)"
  printf '  %-50s' "Plain HTTP (port 80)"
  if [[ $code == 403 ]]; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0} (code ${code:-none})"; fail=1; fi
  code="$(connect_code "https://login-${AURORA_REGION}.cylance.com:8443/")"
  printf '  %-50s' "Aurora host on a non-443 port"
  if [[ $code == 403 ]]; then echo "${C_G}PASS${C_0}"; else echo "${C_R}FAIL${C_0} (code ${code:-none})"; fail=1; fi

  echo
  if (( fail )); then err "One or more checks failed."; return 1; fi
  ok "All checks passed."
  return 0
}

# ----------------------------- status / logs ---------------------------------
show_status() {
  hr; echo "${C_W}Status${C_0}"; hr
  local v; v="$(squid_installed_version || true)"
  printf '  %-22s %s\n' "OS"              "$OS_NAME"
  printf '  %-22s %s\n' "Squid"           "${v:-not installed} (target ${SQUID_VERSION}$( [[ -r ${STATE_DIR}/install-method ]] && echo ", via $(cat "${STATE_DIR}/install-method")" ))"
  printf '  %-22s %s\n' "Service"         "$(svc_running 2>/dev/null && echo "${C_G}running${C_0}" || echo "${C_R}not running${C_0}")"
  printf '  %-22s %s\n' "Listener"        "TCP ${PROXY_PORT}  (${VISIBLE_HOSTNAME})"
  printf '  %-22s %s\n' "Config managed"  "$( [[ -f $CONF ]] && grep -q 'aurora-squid-setup' "$CONF" && echo yes || echo "no - run menu 1 or 3" )"
  printf '  %-22s %s\n' "Aurora region"   "Europe Central (${AURORA_REGION})"
  printf '  %-22s %s\n' "Allowed domains" "$(list_entries "$DOMAINS_FILE" | wc -l)"
  printf '  %-22s %s\n' "Client subnets"  "$(list_entries "$CLIENTS_FILE" | paste -sd' ' -)"
  printf '  %-22s %s\n' "IP addresses"    "$(hostname -I 2>/dev/null | xargs)"
  if command -v nft >/dev/null 2>&1 && [[ -n $(nft_input_chain) ]]; then
    printf '  %-22s %s\n' "Host firewall"   "nftables: $(nft_rules_live) rule(s) loaded, $( b="$(nft_boot_file)"; [[ -n $b ]] && grep -Fq "include \"${NFT_RULES_FILE}\"" "$b" && echo "${C_G}persistent${C_0}" || echo "${C_R}NOT persistent - run menu 6${C_0}" )"
  fi
}

menu_logs() {
  local c
  while true; do
    clear 2>/dev/null; hr; echo "${C_W}Logs${C_0}"; hr
    echo "  1) Last 30 requests"
    echo "  2) Last 30 DENIED requests"
    echo "  3) Follow access log live (Ctrl+C to stop)"
    echo "  4) Destinations seen today (count)"
    echo "  5) Squid service log (last 30 lines)"
    echo "  0) Back"
    read -rp "Choice: " c || return
    case "$c" in
      1) tail -n 30 "$ACCESS_LOG" 2>/dev/null || warn "No access log yet."; pause ;;
      2) grep 'TCP_DENIED' "$ACCESS_LOG" 2>/dev/null | tail -n 30; [[ ${PIPESTATUS[0]} -eq 0 ]] || info "No denied requests logged."; pause ;;
      3) [[ -f $ACCESS_LOG ]] || { warn "No access log yet."; pause; continue; }
         trap ':' INT; tail -n 20 -f "$ACCESS_LOG"; trap - INT; echo ;;
      4) grep "$(date '+%d/%b/%Y')" "$ACCESS_LOG" 2>/dev/null | awk '{print $7, $NF}' | sort | uniq -c | sort -rn | head -n 30
         pause ;;
      5) tail -n 30 "$CACHE_LOG" 2>/dev/null || warn "No service log yet."; pause ;;
      0|"") return ;;
    esac
  done
}

menu_service() {
  local c
  while true; do
    clear 2>/dev/null; hr; echo "${C_W}Service control${C_0}  ($(svc_running 2>/dev/null && echo running || echo stopped))"; hr
    echo "  1) Start (and enable at boot)"
    echo "  2) Stop"
    echo "  3) Restart"
    echo "  4) Reload config (no connection drop for new requests)"
    echo "  5) Detailed status"
    echo "  0) Back"
    read -rp "Choice: " c || return
    case "$c" in
      1) parse_config quiet && svc_start && wait_for_port && ok "Started." || err "Start failed - see ${CACHE_LOG}"; pause ;;
      2) svc_stop && ok "Stopped." || err "Stop failed."; pause ;;
      3) parse_config quiet && svc_restart && wait_for_port && ok "Restarted." || err "Restart failed - see ${CACHE_LOG}"; pause ;;
      4) parse_config quiet && svc_reload && ok "Reloaded." || err "Reload failed."; pause ;;
      5) if have_systemd; then systemctl --no-pager --full status squid | head -n 25; else svc_running && echo "squid is running" || echo "squid is not running"; fi; pause ;;
      0|"") return ;;
    esac
  done
}

# ----------------------------- backup / restore ------------------------------
backup_config() {
  local f; mkdir -p "$BACKUP_DIR"; chmod 700 "$BACKUP_DIR"
  f="${BACKUP_DIR}/aurora-squid-$(hostname -s)-$(date '+%Y%m%d-%H%M%S').tar.gz"
  local items=() i
  for i in "$CONF" "$DOMAINS_FILE" "$CLIENTS_FILE" "$SETTINGS_FILE"; do [[ -f $i ]] && items+=("${i#/}"); done
  (( ${#items[@]} )) || { warn "Nothing to back up yet."; return 1; }
  tar -czf "$f" -C / "${items[@]}" && ok "Backup written: ${f}" || { err "Backup failed."; return 1; }
}

restore_config() {
  local files=() f n i=1
  mapfile -t files < <(ls -1t "${BACKUP_DIR}"/*.tar.gz 2>/dev/null)
  (( ${#files[@]} )) || { warn "No backups in ${BACKUP_DIR}. (Copy one from the other proxy node to restore it here.)"; return 1; }
  for f in "${files[@]}"; do printf '  %2d) %s\n' "$i" "$(basename "$f")"; i=$((i+1)); done
  read -rp "Restore which backup (0 to cancel): " n || return 1
  [[ $n =~ ^[0-9]+$ ]] && (( n >= 1 && n <= ${#files[@]} )) || { info "Cancelled."; return 1; }
  backup_config >/dev/null 2>&1
  tar -xzf "${files[$((n-1))]}" -C / etc/squid || { err "Restore failed."; return 1; }
  load_settings
  if parse_config; then
    svc_running && svc_reload
    ok "Restored $(basename "${files[$((n-1))]}")"
  else
    err "Restored config does not validate on this host - review before starting Squid."
    return 1
  fi
}

menu_maintenance() {
  local c
  while true; do
    clear 2>/dev/null; hr; echo "${C_W}Maintenance${C_0}"; hr
    echo "  1) Back up configuration"
    echo "  2) Restore configuration (also used to clone node 1 onto node 2)"
    echo "  3) Change port / visible hostname"
    echo "  4) Remove leftover build packages (source installs)"
    echo "  0) Back"
    read -rp "Choice: " c || return
    case "$c" in
      1) backup_config; pause ;;
      2) restore_config; pause ;;
      3) if change_settings && write_config; then
           svc_running && { svc_restart && wait_for_port && ok "Restarted on port ${PROXY_PORT}."; }
           warn "If the port changed, update the host firewall (main menu 6), NSG and load balancer."
         fi; pause ;;
      4) purge_build_packages; pause ;;
      0|"") return ;;
    esac
  done
}

# ----------------------------- full install ----------------------------------
full_install() {
  clear 2>/dev/null; hr; echo "${C_W}Full install and configure${C_0}"; hr
  echo "Steps: install Squid ${SQUID_VERSION} -> settings -> allowlists -> config -> firewall -> start -> test"
  echo
  install_squid || { err "Install step failed - stopping."; return 1; }
  echo
  change_settings || return 1
  echo
  if [[ -f $CLIENTS_FILE ]] && [[ -n $(list_entries "$CLIENTS_FILE") ]]; then
    info "Existing client subnets: $(list_entries "$CLIENTS_FILE" | paste -sd' ' -)"
    confirm "Keep them?" y || prompt_clients || return 1
  else
    prompt_clients || { err "At least one client subnet is required."; return 1; }
  fi
  if [[ -f $DOMAINS_FILE ]]; then
    info "Keeping existing Aurora allowlist ($(list_entries "$DOMAINS_FILE" | wc -l) entries)."
  else
    write_default_domains; ok "Aurora Protect allowlist created (${#PROTECT_DOMAINS[@]} hosts, region ${AURORA_REGION})."
  fi
  echo
  [[ -f $CONF ]] && grep -q 'aurora-squid-setup' "$CONF" && backup_config >/dev/null 2>&1
  write_config || return 1
  echo
  configure_firewall || true
  echo
  info "Starting Squid..."
  if svc_restart && wait_for_port; then ok "Squid is running on TCP ${PROXY_PORT}."; else err "Squid did not start - see ${CACHE_LOG}"; return 1; fi
  echo
  run_tests || true
  echo; hr
  echo "${C_W}Next steps outside this VM${C_0}"
  echo "  - NSG / Azure Firewall: allow the OT subnets to this VM on TCP ${PROXY_PORT},"
  echo "    and this VM outbound HTTPS to the hosts in ${DOMAINS_FILE}."
  echo "  - Load balancer: TCP health probe on port ${PROXY_PORT}."
  echo "  - Second node: run this script there, then Maintenance > Restore with a backup"
  echo "    from this node so both proxies carry identical lists."
  echo "  - Agents: point the Aurora proxy setting at <LB-or-VM-IP>:${PROXY_PORT}."
  hr
}

# ----------------------------- main menu -------------------------------------
main_menu() {
  local c
  while true; do
    clear 2>/dev/null
    hr
    echo "${C_W} Aurora proxy (Squid ${SQUID_VERSION}) - setup and management${C_0}"
    hr
    printf ' Squid: %s   Service: %s   Port: %s\n' "$(squid_installed_version 2>/dev/null || echo 'not installed')" "$(svc_running 2>/dev/null && echo running || echo stopped)" "$PROXY_PORT"
    hr
    echo "  1) Full install and configure (guided)"
    echo "  2) Install Squid ${SQUID_VERSION} only"
    echo "  3) Re-write proxy configuration and apply"
    echo "  4) Aurora destination allowlist"
    echo "  5) Allowed client subnets"
    echo "  6) Host firewall rules (ufw / nftables, survives restart)"
    echo "  7) Service control"
    echo "  8) Validate and test"
    echo "  9) Logs"
    echo " 10) Status summary"
    echo " 11) Maintenance (backup, restore, port, cleanup)"
    echo "  0) Exit"
    hr
    read -rp "Choice: " c || { echo; exit 0; }
    case "$c" in
      1)  full_install; pause ;;
      2)  install_squid; pause ;;
      3)  if write_config; then
            if svc_running; then svc_reload && ok "Squid reloaded."; else confirm "Squid is not running. Start it now?" y && svc_start && wait_for_port && ok "Started."; fi
          fi; pause ;;
      4)  menu_domains ;;
      5)  menu_clients ;;
      6)  if [[ -z $(list_entries "$CLIENTS_FILE") ]]; then err "Define the client subnets first (menu 5)."; else configure_firewall; fi; pause ;;
      7)  menu_service ;;
      8)  run_tests; pause ;;
      9)  menu_logs ;;
      10) show_status; pause ;;
      11) menu_maintenance ;;
      0)  exit 0 ;;
      *)  ;;
    esac
  done
}

# ----------------------------- entry -----------------------------------------
require_root
mkdir -p "$STATE_DIR" "$BACKUP_DIR"; chmod 700 "$BACKUP_DIR"
touch "$SETUP_LOG" 2>/dev/null; chmod 600 "$SETUP_LOG" 2>/dev/null
detect_os
load_settings
main_menu
