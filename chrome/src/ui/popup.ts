interface ReaderStatus {
  paired: boolean;
  relays: string[];
  pending: number;
  delivery: { delivered: number; failed: number };
}

async function initPopup(): Promise<void> {
  const badgeEl = document.getElementById("badge");
  const statusEl = document.getElementById("status");
  const openBtn = document.getElementById("open") as HTMLButtonElement | null;
  const retryBtn = document.getElementById("retry") as HTMLButtonElement | null;
  const optionsBtn = document.getElementById("options") as HTMLButtonElement | null;
  if (!badgeEl || !statusEl || !openBtn || !retryBtn || !optionsBtn) return;

  try {
    const s = (await chrome.runtime.sendMessage({ kind: "reader-status" })) as ReaderStatus;
    if (s.paired) {
      badgeEl.className = "pill ok";
      badgeEl.textContent = "Connected";
      const parts = [
        `${s.relays.length} encrypted relay${s.relays.length === 1 ? "" : "s"}`,
        `${s.pending} pending`,
        `${s.delivery.delivered} delivered`,
      ];
      if (s.delivery.failed > 0) parts.push(`${s.delivery.failed} failed`);
      statusEl.textContent = parts.join(" · ");
      openBtn.textContent = "Re-pair or add device";
      retryBtn.hidden = s.pending === 0 && s.delivery.failed === 0;
    } else {
      badgeEl.className = "pill warn";
      badgeEl.textContent = "Not paired";
      statusEl.textContent = "On Android, open Reader → Settings → Connect Chrome. Use your phone to scan the QR code on the next page.";
      openBtn.className = "primary";
      retryBtn.hidden = true;
    }
  } catch {
    badgeEl.className = "pill warn";
    badgeEl.textContent = "Offline";
    statusEl.textContent = "Unable to reach Reader background service.";
  }

  openBtn.addEventListener("click", () => {
    void chrome.tabs.create({ url: chrome.runtime.getURL("src/ui/pairing.html") });
  });
  optionsBtn.addEventListener("click", () => {
    void chrome.runtime.openOptionsPage();
  });
  retryBtn.addEventListener("click", async () => {
    retryBtn.disabled = true;
    retryBtn.textContent = "Retrying…";
    await chrome.runtime.sendMessage({ kind: "reader-retry" });
    location.reload();
  });
}

void initPopup();
