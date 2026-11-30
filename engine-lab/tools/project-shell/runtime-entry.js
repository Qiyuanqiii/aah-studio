import "./sandbox-globals.js";
import { Bash, InMemoryFs } from "just-bash/browser";

const allowedCommands = [
  "awk", "basename", "cat", "cmp", "comm", "cut", "diff", "dirname",
  "echo", "expr", "false", "find", "grep", "head", "ls", "mkdir", "paste",
  "printf", "pwd", "sed", "seq", "sort", "tail", "tee", "touch", "tr",
  "true", "uniq", "wc", "xargs",
];

globalThis.runAahProjectScript = async (script, input) => {
  const shell = new Bash({
    fs: new InMemoryFs({ "/workspace/input": input }),
    cwd: "/workspace",
    env: { HOME: "/workspace", LANG: "C.UTF-8" },
    commands: allowedCommands,
    executionLimitProfile: "hardened",
    executionLimits: {
      maxCallDepth: 30,
      maxCommandCount: 1000,
      maxLoopIterations: 500,
      maxOutputSize: 8192,
      maxStringLength: 131072,
    },
  });
  const { stdout, stderr, exitCode } = await shell.exec(script, { stdin: input });
  const maxLength = 4096;
  return JSON.stringify({
    exit: exitCode,
    stdout: stdout.slice(0, maxLength),
    stderr: stderr.slice(0, maxLength),
    truncated: stdout.length > maxLength || stderr.length > maxLength,
  });
};
