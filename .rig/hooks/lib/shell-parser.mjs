import { homedir } from 'node:os';
import path from 'node:path';

const WRAPPERS = new Set(['sudo', 'env', 'nohup', 'time', 'command', 'exec']);
const ASSIGN_RE = /^[A-Za-z_][A-Za-z0-9_]*=/;

function findUnquotedHeredocDelimiter(line) {
  let inSingle = false;
  let inDouble = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (!inDouble && ch === "'") { inSingle = !inSingle; continue; }
    if (!inSingle && ch === '"') { inDouble = !inDouble; continue; }
    if (!inSingle && ch === '\\') { i++; continue; }
    if (inSingle || inDouble) continue;
    if (ch === '#') break;
    if (ch === '<' && line[i + 1] === '<') {
      if (line[i + 2] === '<') {
        while (i + 1 < line.length && line[i + 1] === '<') i++;
        continue;
      }
      const m = /^<<-?\s*(?:'([^']+)'|"([^"]+)"|([A-Za-z_][A-Za-z0-9_]*))/.exec(line.slice(i));
      if (m) return m[1] ?? m[2] ?? m[3];
    }
  }
  return null;
}

/** Strips heredoc bodies while preserving command lines and heredoc headers. */
export function stripHeredocs(cmd) {
  if (typeof cmd !== 'string') return '';
  const out = [];
  let endToken = null;
  for (const line of cmd.split('\n')) {
    if (endToken !== null) {
      if (line.trim() === endToken) endToken = null;
      continue;
    }
    const delim = findUnquotedHeredocDelimiter(line);
    if (delim !== null) endToken = delim;
    out.push(line);
  }
  return out.join('\n');
}

function scanCommandSubstitutionEnd(str, idx) {
  let depth = 1;
  let j = idx + 2;
  let inDouble = false;
  while (j < str.length && depth > 0) {
    const c = str[j];
    if (!inDouble && c === "'") {
      j++;
      while (j < str.length && str[j] !== "'") j++;
      if (j < str.length) j++;
      continue;
    }
    if (c === '"') { inDouble = !inDouble; j++; continue; }
    if (c === '\\') { j += 2; continue; }
    if (c === '(') depth++;
    else if (c === ')' && --depth === 0) return j + 1;
    j++;
  }
  return j;
}

function scanBacktickEnd(str, idx) {
  let j = idx + 1;
  while (j < str.length) {
    if (str[j] === '\\') { j += 2; continue; }
    if (str[j] === '`') return j + 1;
    j++;
  }
  return j;
}

function readWordToken(str, startIdx) {
  let i = startIdx;
  let value = '';
  let hadQuotes = false;
  while (i < str.length && !/\s/.test(str[i])) {
    const ch = str[i];
    if (ch === "'") {
      hadQuotes = true;
      i++;
      while (i < str.length && str[i] !== "'") value += str[i++];
      if (i < str.length) i++;
    } else if (ch === '"') {
      hadQuotes = true;
      i++;
      while (i < str.length && str[i] !== '"') {
        if (str[i] === '\\' && i + 1 < str.length) {
          const next = str[i + 1];
          value += (next === '"' || next === '\\' || next === '`') ? next : str[i] + next;
          i += 2;
        } else {
          value += str[i++];
        }
      }
      if (i < str.length) i++;
    } else if (ch === '\\' && i + 1 < str.length) {
      value += str[i + 1];
      i += 2;
    } else if (ch === '$' && str[i + 1] === '(') {
      const end = scanCommandSubstitutionEnd(str, i);
      value += str.slice(i, end);
      i = end;
    } else if (ch === '`') {
      const end = scanBacktickEnd(str, i);
      value += str.slice(i, end);
      i = end;
    } else {
      value += ch;
      i++;
    }
  }
  return { value, nextIndex: i, hadContent: hadQuotes || i > startIdx };
}

/** Quote-aware shell word tokenizer. */
export function tokenize(seg) {
  if (typeof seg !== 'string') return [];
  const tokens = [];
  let i = 0;
  while (i < seg.length) {
    while (i < seg.length && /\s/.test(seg[i])) i++;
    if (i >= seg.length) break;
    const { value, nextIndex, hadContent } = readWordToken(seg, i);
    if (hadContent) tokens.push(value);
    i = nextIndex > i ? nextIndex : i + 1;
  }
  return tokens;
}

const WRAPPER_SPECS = {
  sudo: {
    shortVal: new Set('ugCDRTprtUhac'.split('')),
    longVal: new Set([
      '--user', '--group', '--close-from', '--chdir', '--chroot',
      '--command-timeout', '--prompt', '--role', '--type', '--other-user',
      '--host', '--auth-type', '--login-class',
    ]),
  },
  env: {
    shortVal: new Set('uCSa'.split('')),
    longVal: new Set(['--unset', '--chdir', '--split-string', '--argv0']),
    singleDash: true,
  },
  exec: { shortVal: new Set(['a']) },
  time: { shortVal: new Set(['f', 'o']), longVal: new Set(['--format', '--output']) },
  nohup: {},
  command: {},
};

/**
 * Strips leading env assignments, wrapper binaries (`sudo`, `env`, `nohup`, `time`, `command`, `exec`),
 * and their flags/option arguments (governed by docs/adr/0007-thin-ergonomic-bump-stops-over-userland-dlp.md).
 */
export function stripWrappers(tokens) {
  if (!Array.isArray(tokens)) {
    return { bin: null, rest: [], envAssignments: [], wrappers: [] };
  }
  let i = 0;
  const envAssignments = [];
  const wrappers = [];
  while (i < tokens.length) {
    const t = tokens[i];
    if (ASSIGN_RE.test(t)) { envAssignments.push(t); i++; continue; }
    const base = path.basename(t);
    if (!WRAPPERS.has(base)) break;

    if (base === 'command') {
      let j = i + 1;
      let isLookup = false;
      while (j < tokens.length) {
        const tok = tokens[j];
        if (tok === '--' || !tok.startsWith('-') || tok === '-') break;
        if (/^-[A-Za-z]*[vV]/.test(tok)) { isLookup = true; break; }
        j++;
      }
      if (isLookup) break;
    }

    wrappers.push(base);
    i++;
    const spec = WRAPPER_SPECS[base];
    while (i < tokens.length) {
      const tok = tokens[i];
      if (tok === '--') { i++; break; }
      if (tok === '-') {
        if (spec.singleDash) { i++; continue; }
        break;
      }
      if (!tok.startsWith('-')) break;
      if (tok.startsWith('--')) {
        if (!tok.includes('=') && spec.longVal?.has(tok) && i + 1 < tokens.length) i++;
        i++;
        continue;
      }
      if (spec.shortVal) {
        for (let c = 1; c < tok.length; c++) {
          if (spec.shortVal.has(tok[c])) {
            if (c === tok.length - 1 && i + 1 < tokens.length) i++;
            break;
          }
        }
      }
      i++;
    }
  }
  return {
    bin: tokens[i] ? path.basename(tokens[i]) : null,
    rest: tokens.slice(i + 1),
    envAssignments,
    wrappers,
  };
}

/** Returns the target directory if a token list invokes `cd`, otherwise null. */
export function parseCdSegment(tokens) {
  const { bin, rest } = stripWrappers(tokens);
  if (bin !== 'cd') return null;
  for (let i = 0; i < rest.length; i++) {
    if (rest[i] === '--') return rest[i + 1] ?? null;
    if (rest[i].startsWith('-')) continue;
    return rest[i];
  }
  return null;
}

/** Extracts nested command strings from `bash|sh|zsh|dash -c <cmd>` and `eval <cmd...>`. */
export function parseNestedCommand(tokens) {
  const { bin, rest } = stripWrappers(tokens);
  if (!bin) return null;
  if (bin === 'bash' || bin === 'sh' || bin === 'zsh' || bin === 'dash') {
    for (let j = 0; j < rest.length - 1; j++) {
      if (rest[j] === '--') break;
      if (rest[j] === '-c' || /^-[A-Za-z]*c$/.test(rest[j])) return rest[j + 1];
    }
    return null;
  }
  return bin === 'eval' && rest.length > 0 ? rest.join(' ') : null;
}

/** Recursively extracts `$(...)` and backtick command substitutions outside single quotes. */
export function extractSubshells(str) {
  if (typeof str !== 'string') return [];
  const subshells = [];
  let i = 0;
  let inDouble = false;
  while (i < str.length) {
    const ch = str[i];
    if (!inDouble && ch === "'") {
      i++;
      while (i < str.length && str[i] !== "'") i++;
      if (i < str.length) i++;
    } else if (ch === '"') {
      inDouble = !inDouble;
      i++;
    } else if (ch === '\\') {
      i += 2;
    } else if (ch === '$' && str[i + 1] === '(') {
      const end = scanCommandSubstitutionEnd(str, i);
      subshells.push(str.slice(i + 2, end > i + 2 && str[end - 1] === ')' ? end - 1 : end));
      i = end;
    } else if (ch === '`') {
      const end = scanBacktickEnd(str, i);
      subshells.push(str.slice(i + 1, end > i + 1 && str[end - 1] === '`' ? end - 1 : end));
      i = end;
    } else {
      i++;
    }
  }
  return subshells;
}

function splitTopLevel(str, mode) {
  const parts = [];
  let start = 0;
  let i = 0;
  let atWordBoundary = true;
  let trailingPipe = false;
  const scoped = mode === 'scoped-lists';
  const enterStack = [];
  const cut = (endIdx, step) => {
    const raw = str.slice(start, endIdx).trim();
    if (raw) parts.push(scoped ? { type: 'list', raw } : raw);
    i = endIdx + step;
    start = i;
    atWordBoundary = true;
    trailingPipe = false;
  };
  while (i < str.length) {
    const ch = str[i];
    if (ch === "'") {
      i++;
      while (i < str.length && str[i] !== "'") i++;
      if (i < str.length) i++;
      atWordBoundary = false;
      trailingPipe = false;
      continue;
    }
    if (ch === '"') {
      i++;
      while (i < str.length && str[i] !== '"') i += str[i] === '\\' ? 2 : 1;
      if (i < str.length) i++;
      atWordBoundary = false;
      trailingPipe = false;
      continue;
    }
    if (ch === '\\') { i += 2; atWordBoundary = false; trailingPipe = false; continue; }
    if ((ch === '$' || ch === '<' || ch === '>') && str[i + 1] === '(') { i = scanCommandSubstitutionEnd(str, i); atWordBoundary = false; trailingPipe = false; continue; }
    if (ch === '`') { i = scanBacktickEnd(str, i); atWordBoundary = false; trailingPipe = false; continue; }
    if (ch === '#' && atWordBoundary) {
      const nl = str.indexOf('\n', i);
      if (scoped) {
        const raw = str.slice(start, i).trim();
        if (raw) parts.push({ type: 'list', raw });
        if (nl === -1) { start = str.length; break; }
        start = i = nl + 1;
      } else {
        i = nl === -1 ? str.length : nl + 1;
      }
      atWordBoundary = true;
      trailingPipe = false;
      continue;
    }
    if (scoped) {
      if (ch === ';' || ch === '\n') { cut(i, 1); continue; }
      if ((ch === '&' && str[i + 1] === '&') || (ch === '|' && str[i + 1] === '|')) { cut(i, 2); continue; }
      if (ch === '&') {
        const prev = i > 0 ? str[i - 1] : '';
        const next = str[i + 1] ?? '';
        if (next !== '>' && prev !== '>' && prev !== '<' && prev !== '|') { cut(i, 1); continue; }
      }
      if (ch === '|' && str[i + 1] === '&') { trailingPipe = true; i += 2; atWordBoundary = true; continue; }
      if (ch === '|' && str[i - 1] !== '>') { trailingPipe = true; i++; atWordBoundary = true; continue; }
      if (ch === '(') {
        // Mark the upstream list piped when followed by `|` / `|&` into a non-empty subshell (docs/adr/0007-thin-ergonomic-bump-stops-over-userland-dlp.md Decision 2).
        const pipedIntoSubshell = trailingPipe && /^\s*[^\s)]/.test(str.slice(i + 1));
        const prevLen = parts.length;
        cut(i, 1);
        if (pipedIntoSubshell && parts.length > prevLen) parts[parts.length - 1].piped = true;
        enterStack.push(parts.length);
        parts.push({ type: 'enter' });
        continue;
      }
      if (ch === ')') {
        cut(i, 1);
        if (enterStack.length > 0) {
          const enterIdx = enterStack.pop();
          if (/^[ \t]*\|(?!\|)&?\s*[^\s;|&#)]/.test(str.slice(i))) {
            for (let k = enterIdx + 1; k < parts.length; k++) {
              if (parts[k].type === 'list') parts[k].piped = true;
            }
          }
        }
        parts.push({ type: 'exit' });
        continue;
      }
    } else if (mode === 'pipeline') {
      if (ch === '|' && str[i + 1] === '|') { i += 2; atWordBoundary = true; continue; }
      if (ch === '|' && str[i + 1] === '&') { cut(i, 2); continue; }
      if (ch === '|' && str[i - 1] !== '>') { cut(i, 1); continue; }
    }
    atWordBoundary = /\s/.test(ch);
    if (!atWordBoundary) trailingPipe = false;
    i++;
  }
  const tail = str.slice(start).trim();
  if (tail) parts.push(scoped ? { type: 'list', raw: tail } : tail);
  return parts;
}

/**
 * Expands `~` and `~/` against `homeDir` and resolves relative paths against `cwd`
 * (governed by docs/adr/0004-strict-unrigged-repository-isolation.md Decision 3).
 */
export function resolveShellPath(targetPath, cwd, homeDir = homedir()) {
  if (typeof targetPath !== 'string' || !targetPath.trim()) return null;
  const trimmed = targetPath.trim();
  if (trimmed === '~') return path.resolve(homeDir);
  if (trimmed.startsWith('~/')) return path.resolve(homeDir, trimmed.slice(2));
  return path.isAbsolute(trimmed) ? path.resolve(trimmed) : path.resolve(cwd, trimmed);
}

/**
 * Traverses shell command stages in execution order with `~`-aware `cd` tracking,
 * lexically scoped unquoted `(...)` subshells, piped-subshell `isPiped` propagation,
 * command substitutions (`$(...)`, backticks), and nested shell invocations (`bash -c`, `eval`)
 * (governed by docs/adr/0004-strict-unrigged-repository-isolation.md Decision 3 and
 * docs/adr/0007-thin-ergonomic-bump-stops-over-userland-dlp.md Decision 2).
 *
 * Returning `false` from `visitor` stops traversal early.
 * `onSkip(reason)` is called with `'empty'` or `'max-depth'` when a nested shell or
 * command substitution is skipped without inspection.
 */
export function traverseShellCommand(command, cwd, visitor, { homeDir = homedir(), maxDepth = 10, onSkip } = {}) {
  const walk = (cmd, baseCwd, depth, outerPiped = false) => {
    if (typeof cmd !== 'string' || !cmd.trim() || depth > maxDepth) {
      if (depth > 0) {
        // Callers granting explicitAllow opt in via onSkip; other guards only scan reachable stages.
        onSkip?.(depth > maxDepth ? 'max-depth' : 'empty');
      }
      return true;
    }
    let activeCwd = baseCwd;
    const cwdStack = [];

    for (const item of splitTopLevel(stripHeredocs(cmd), 'scoped-lists')) {
      if (item.type === 'enter') {
        cwdStack.push(activeCwd);
        continue;
      }
      if (item.type === 'exit') {
        if (cwdStack.length > 0) activeCwd = cwdStack.pop();
        continue;
      }
      const stages = splitTopLevel(item.raw, 'pipeline');
      if (stages.length === 1) {
        const cdTarget = parseCdSegment(tokenize(stages[0]));
        if (cdTarget) {
          activeCwd = resolveShellPath(cdTarget, activeCwd, homeDir) || activeCwd;
          continue;
        }
      }
      for (let idx = 0; idx < stages.length; idx++) {
        const raw = stages[idx];
        const stagePiped = outerPiped || Boolean(item.piped) || idx < stages.length - 1;
        for (const sub of extractSubshells(raw)) {
          if (walk(sub, activeCwd, depth + 1) === false) return false;
        }
        const tokens = tokenize(raw);
        const parsed = stripWrappers(tokens);
        const nested = parseNestedCommand(tokens);
        if (nested !== null) {
          // Inherit enclosing stage's pipe state so nested shells reflect stdout piping without fd-level AST tracking (docs/adr/0007-thin-ergonomic-bump-stops-over-userland-dlp.md Decision 2).
          if (walk(nested, activeCwd, depth + 1, stagePiped) === false) return false;
          continue;
        }
        const cont = visitor({
          raw,
          tokens,
          bin: parsed.bin,
          rest: parsed.rest,
          wrappers: parsed.wrappers,
          envAssignments: parsed.envAssignments,
          cwd: activeCwd,
          isPiped: stagePiped,
        });
        if (cont === false) return false;
      }
    }
    return true;
  };
  return walk(command, cwd, 0);
}

/** Returns true if a single stage string contains an unquoted stdout redirection (`>`, `>>`, `>|`, `&>`, `&>>`, `1>`). */
export function hasStdoutRedirect(rawStage) {
  if (typeof rawStage !== 'string' || !rawStage.includes('>')) return false;
  let i = 0;
  let atWordBoundary = true;
  while (i < rawStage.length) {
    const ch = rawStage[i];
    if (ch === "'") { i++; while (i < rawStage.length && rawStage[i] !== "'") i++; if (i < rawStage.length) i++; atWordBoundary = false; continue; }
    if (ch === '"') { i++; while (i < rawStage.length && rawStage[i] !== '"') i += rawStage[i] === '\\' ? 2 : 1; if (i < rawStage.length) i++; atWordBoundary = false; continue; }
    if (ch === '\\') { i += 2; atWordBoundary = false; continue; }
    if (ch === '$' && rawStage[i + 1] === '(') { i = scanCommandSubstitutionEnd(rawStage, i); atWordBoundary = false; continue; }
    if (ch === '`') { i = scanBacktickEnd(rawStage, i); atWordBoundary = false; continue; }
    if (ch === '#' && atWordBoundary) break;
    if (ch === '>') {
      const prev = i > 0 ? rawStage[i - 1] : '';
      const beforePrev = i > 1 ? rawStage[i - 2] : '';
      const next = rawStage[i + 1] ?? '';
      if (prev === '<') { i++; continue; }
      if (/[0-9]/.test(prev) && (i === 1 || /[\s;|&()]/.test(beforePrev))) {
        if (prev === '1') return true;
        i++;
        continue;
      }
      if (next === '&') {
        const afterAmp = rawStage.slice(i + 2).trimStart();
        if (/^(?:\d+|-)(?:\s|$|[;|&)])/.test(afterAmp)) { i += 2; continue; }
        return true;
      }
      return true;
    }
    atWordBoundary = /\s/.test(ch);
    i++;
  }
  return false;
}
