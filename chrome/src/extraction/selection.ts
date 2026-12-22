// Reading what the owner selected, with its structure.

export interface SelectionSnapshot {
  /** What the browser shows as selected; decides what "the same text" means. */
  text: string;
  /** The same range as markup, or "" where the browser offers none. */
  html: string;
}

/**
 * Runs in the page, also through chrome.scripting.executeScript, which sends
 * the function's source. It must not refer to anything outside its own body.
 */
export function readSelection(): SelectionSnapshot {
  const selection = window.getSelection();
  const text = selection?.toString() ?? "";
  if (!selection || !text.trim() || !selection.rangeCount) return { text, html: "" };
  const shells = /^(?:PRE|CODE|TABLE|THEAD|TBODY|TFOOT|TR|UL|OL|BLOCKQUOTE)$/;
  const holder = document.createElement("div");
  for (let index = 0; index < selection.rangeCount; index++) {
    const range = selection.getRangeAt(index);
    let part: Node = range.cloneContents();
    // A few table rows or code lines mean nothing without what contains them.
    let around = range.commonAncestorContainer instanceof Element
      ? range.commonAncestorContainer : range.commonAncestorContainer.parentElement;
    while (around && shells.test(around.tagName)) {
      const shell = around.cloneNode(false) as Element;
      shell.append(part);
      part = shell;
      around = around.parentElement;
    }
    holder.append(part);
  }
  for (const own of holder.querySelectorAll("[data-reader-ui], script, style, button")) own.remove();
  return { text, html: holder.innerHTML.length > 4 * 1024 * 1024 ? "" : holder.innerHTML };
}
