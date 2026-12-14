(() => {
  const section = document.querySelector(".campus-map");
  if (!section) return;
  const viewport = section.querySelector(".campus-map-viewport");
  const content = viewport.querySelector(".campus-map-content");
  const pins = [...content.querySelectorAll(".campus-pin")];
  const controls = section.querySelector(".campus-map-controls");
  const zoomIn = controls.querySelector("[data-map-action=in]");
  const zoomOut = controls.querySelector("[data-map-action=out]");
  const reset = controls.querySelector("[data-map-action=reset]");
  const popup = viewport.querySelector(".campus-popup");
  const severity = ["inspection_candidate", "caution", "pending", "normal"];
  const minZoom = 1;
  const maxZoom = 4;
  let zoom = minZoom;
  let x = 0;
  let y = 0;
  let drag;
  let popupOwner;
  let lastLayout;

  // Save only the viewport in this tab. Detail tabs and the close link retain the filters.
  const storageKey = "senseloop.campusView";
  const filterKey = [...document.querySelectorAll(".filter-form select")].map(el => el.value).join("/");
  try {
    const saved = JSON.parse(sessionStorage.getItem(storageKey));
    if (saved && saved.filters === filterKey && [saved.zoom, saved.x, saved.y].every(Number.isFinite)) {
      zoom = Math.max(minZoom, Math.min(maxZoom, saved.zoom));
      x = saved.x;
      y = saved.y;
    }
  } catch { /* Storage may be disabled. */ }

  function saveView() {
    try {
      sessionStorage.setItem(storageKey, JSON.stringify({ filters: filterKey, zoom, x, y }));
    } catch { /* The map is also usable without session storage. */ }
  }

  function closePopup(restoreFocus = false) {
    if (!popupOwner) return;
    const owner = popupOwner;
    popupOwner = null;
    popup.hidden = true;
    popup.replaceChildren();
    owner.removeAttribute("aria-describedby");
    if (owner.matches("button")) owner.setAttribute("aria-expanded", "false");
    if (restoreFocus) owner.focus({ preventScroll: true });
  }

  function placePopup(owner) {
    const frame = viewport.getBoundingClientRect();
    const pin = owner.getBoundingClientRect();
    const pad = 8;
    const left = pin.left - frame.left + (pin.width - popup.offsetWidth) / 2;
    const below = pin.bottom - frame.top + pad;
    const above = pin.top - frame.top - popup.offsetHeight - pad;
    const top = below + popup.offsetHeight <= frame.height - pad ? below : above;
    popup.style.left = Math.max(pad, Math.min(left, frame.width - popup.offsetWidth - pad)) + "px";
    popup.style.top = Math.max(pad, Math.min(top, frame.height - popup.offsetHeight - pad)) + "px";
  }

  function makeElement(tag, text, className) {
    const element = document.createElement(tag);
    element.textContent = text;
    element.className = className;
    return element;
  }

  function showPreview(pin) {
    if (popupOwner?.matches("button") || pin.hidden) return;
    closePopup();
    popupOwner = pin;
    const data = pin.dataset;
    popup.className = "campus-popup campus-preview";
    popup.setAttribute("role", "tooltip");
    popup.id = "campus-preview";
    pin.setAttribute("aria-describedby", popup.id);
    popup.append(
      makeElement("strong", pin.getAttribute("aria-label") + " · 재확인 " + data.need, "preview-title"),
      makeElement("b", data.values, "preview-values"),
      makeElement("small", "Map · " + data.measured, "preview-time"),
      makeElement("small", "마지막 Direct 이력 · " + data.history, "preview-time"),
      makeElement("p", data.reason, "preview-reason")
    );
    popup.hidden = false;
    placePopup(pin);
  }

  function showGroup(button, members) {
    const wasOpen = popupOwner === button;
    closePopup();
    if (wasOpen) return;
    popupOwner = button;
    popup.className = "campus-popup campus-choices";
    popup.removeAttribute("id");
    popup.setAttribute("role", "group");
    popup.setAttribute("aria-label", "밀집 센서 선택");
    button.setAttribute("aria-expanded", "true");
    const bar = makeElement("div", "주변 센서 " + members.length + "대", "choices-heading");
    const close = makeElement("button", "닫기", "choices-close");
    close.type = "button";
    close.addEventListener("click", () => closePopup(true));
    bar.append(close);
    popup.append(bar);
    for (const pin of members) {
      const link = makeElement("a", "", "choice-link " + severity.find(key => pin.classList.contains(key)));
      link.href = pin.href;
      link.append(
        makeElement("strong", pin.getAttribute("aria-label"), "choice-name"),
        makeElement("span", pin.dataset.values, "choice-values"),
        makeElement("small", "Map · " + pin.dataset.measured, "preview-time"),
        makeElement("small", "마지막 Direct 이력 · " + pin.dataset.history, "preview-time"),
        makeElement("span", pin.dataset.reason, "preview-reason")
      );
      popup.append(link);
    }
    popup.hidden = false;
    popup.scrollTop = 0;
    placePopup(button);
    popup.querySelector("a").focus({ preventScroll: true });
  }

  // Merge the closest overlapping pair, then re-check the new centre.
  // Using screen pixels also separates neighbouring markers as the map zooms in.
  function groupPins() {
    const width = content.clientWidth;
    const height = content.clientHeight;
    const layout = [width, height, zoom].join("/");
    if (!width || !height || layout === lastLayout || !pins.length) return;
    lastLayout = layout;
    closePopup();
    content.querySelectorAll(".campus-cluster").forEach(button => button.remove());
    const groups = pins.map(pin => {
      pin.hidden = false;
      return {
        x: parseFloat(pin.style.getPropertyValue("--pin-x")) / 100,
        y: parseFloat(pin.style.getPropertyValue("--pin-y")) / 100,
        members: [pin]
      };
    });
    const spacing = pins[0].offsetWidth + 4;
    while (groups.length > 1) {
      let closest = spacing;
      let pair;
      for (let i = 0; i < groups.length; i++) {
        for (let j = i + 1; j < groups.length; j++) {
          const dx = Math.abs(groups[i].x - groups[j].x) * width * zoom;
          const dy = Math.abs(groups[i].y - groups[j].y) * height * zoom;
          if (Math.max(dx, dy) < closest) {
            closest = Math.max(dx, dy);
            pair = [i, j];
          }
        }
      }
      if (!pair) break;
      const a = groups[pair[0]];
      const b = groups.splice(pair[1], 1)[0];
      const weight = b.members.length / (a.members.length + b.members.length);
      a.x += (b.x - a.x) * weight;
      a.y += (b.y - a.y) * weight;
      a.members.push(...b.members);
    }
    for (const group of groups) {
      if (group.members.length === 1) continue;
      const rank = pin => severity.findIndex(key => pin.classList.contains(key));
      group.members.sort((a, b) => rank(a) - rank(b) || a.textContent.localeCompare(b.textContent));
      const worst = group.members[0];
      const button = makeElement("button", group.members.length + "대", "campus-cluster " + severity[rank(worst)]);
      button.type = "button";
      button.style.setProperty("--pin-x", group.x * 100 + "%");
      button.style.setProperty("--pin-y", group.y * 100 + "%");
      button.setAttribute("aria-expanded", "false");
      button.setAttribute("aria-label", "센서 " + group.members.length + "대 · " + worst.getAttribute("aria-label") + " 등");
      if (group.members.some(pin => pin.hasAttribute("aria-current"))) button.classList.add("contains-current");
      button.addEventListener("click", () => showGroup(button, group.members));
      content.querySelector("nav").append(button);
      for (const pin of group.members) pin.hidden = true;
    }
  }

  function draw() {
    x = Math.max(1 - zoom, Math.min(0, x));
    y = Math.max(1 - zoom, Math.min(0, y));
    content.style.transform = `translate(${x * 100}%, ${y * 100}%) scale(${zoom})`;
    content.style.setProperty("--pin-scale", 1 / zoom);
    viewport.classList.toggle("is-zoomed", zoom > minZoom);
    zoomIn.disabled = zoom === maxZoom;
    zoomOut.disabled = reset.disabled = zoom === minZoom;
    groupPins();
  }

  function setZoom(value) {
    const next = Math.max(minZoom, Math.min(maxZoom, value));
    x = 0.5 - (0.5 - x) * next / zoom;
    y = 0.5 - (0.5 - y) * next / zoom;
    zoom = next;
    draw();
    saveView();
  }

  zoomIn.addEventListener("click", () => setZoom(zoom * 1.5));
  zoomOut.addEventListener("click", () => setZoom(zoom / 1.5));
  reset.addEventListener("click", () => setZoom(minZoom));
  for (const pin of pins) {
    pin.addEventListener("pointerenter", event => {
      if (event.pointerType === "mouse") showPreview(pin);
    });
    pin.addEventListener("pointerleave", () => {
      if (popupOwner === pin) closePopup();
    });
    pin.addEventListener("blur", () => {
      if (popupOwner === pin) closePopup();
    });
  }
  document.addEventListener("pointerdown", event => {
    if (popupOwner && !popup.contains(event.target) && event.target !== popupOwner) closePopup();
  });
  document.addEventListener("keydown", event => {
    if (event.key === "Escape" && popupOwner) closePopup(true);
  });
  viewport.addEventListener("pointerdown", (event) => {
    if (zoom === minZoom || !event.isPrimary || event.button !== 0 || event.target.closest("a, button, .campus-popup")) return;
    const { width, height } = viewport.getBoundingClientRect();
    drag = { id: event.pointerId, x: event.clientX, y: event.clientY, width, height };
    viewport.setPointerCapture(event.pointerId);
    viewport.classList.add("is-dragging");
  });
  viewport.addEventListener("pointermove", (event) => {
    if (drag?.id !== event.pointerId) return;
    x += (event.clientX - drag.x) / drag.width;
    y += (event.clientY - drag.y) / drag.height;
    drag.x = event.clientX;
    drag.y = event.clientY;
    draw();
  });
  viewport.addEventListener("lostpointercapture", () => {
    drag = null;
    viewport.classList.remove("is-dragging");
    saveView();
  });
  viewport.addEventListener("keydown", (event) => {
    if (event.target !== viewport || event.ctrlKey || event.metaKey || event.altKey) return;
    const pan = { ArrowLeft: [0.15, 0], ArrowRight: [-0.15, 0],
      ArrowUp: [0, 0.15], ArrowDown: [0, -0.15] }[event.key];
    if (event.key === "+" || event.key === "=") setZoom(zoom * 1.5);
    else if (event.key === "-") setZoom(zoom / 1.5);
    else if (event.key === "Home") setZoom(minZoom);
    else if (Array.isArray(pan) && zoom > minZoom) {
      x += pan[0];
      y += pan[1];
      draw();
      saveView();
    } else return;
    event.preventDefault();
  });
  viewport.addEventListener("focusin", event => {
    const target = event.target;
    if (!target.matches(".campus-pin, .campus-cluster")) return;
    const view = viewport.getBoundingClientRect();
    const pin = target.getBoundingClientRect();
    if (zoom > minZoom && (pin.left < view.left || pin.right > view.right
        || pin.top < view.top || pin.bottom > view.bottom)) {
      x += (view.left + view.width / 2 - pin.left - pin.width / 2) / view.width;
      y += (view.top + view.height / 2 - pin.top - pin.height / 2) / view.height;
      draw();
      saveView();
    }
    if (target.matches(".campus-pin")) showPreview(target);
  });
  popup.addEventListener("focusout", event => {
    if (!popup.contains(event.relatedTarget) && event.relatedTarget !== popupOwner) closePopup();
  });

  draw();
  controls.hidden = false;
  new ResizeObserver(groupPins).observe(viewport);
})();
