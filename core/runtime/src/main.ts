import { NeximeServer } from "./server";

function parseCliArgs(argv: string[]): {
  unixSocketPath?: string;
  host?: string;
  port?: number;
} {
  const opts: { unixSocketPath?: string; host?: string; port?: number } = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--socket" && argv[i + 1]) {
      opts.unixSocketPath = argv[++i];
    } else if (a === "--host" && argv[i + 1]) {
      opts.host = argv[++i];
    } else if (a === "--port" && argv[i + 1]) {
      opts.port = Number.parseInt(argv[++i], 10);
    }
  }
  return opts;
}

async function main(): Promise<void> {
  const cli = parseCliArgs(process.argv.slice(2));
  const server = new NeximeServer(cli);
  await server.start();

  console.log(
    `[nexime-core] Ready! Unix=${server.unixSocketPath} HTTP=http://${server.host}:${server.port} Plugins=${server.pipeline.pluginHost.getDiagnostics().length}`
  );

  let shuttingDown = false;
  const shutdown = async (sig: string) => {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`[nexime-core] Caught ${sig}, shutting down...`);
    await server.stop();
    process.exit(0);
  };

  process.on("SIGINT", () => void shutdown("SIGINT"));
  process.on("SIGTERM", () => void shutdown("SIGTERM"));
}

if (import.meta.main) {
  main().catch((err) => {
    console.error("[nexime-core] Fatal startup error:", err);
    process.exit(1);
  });
}
