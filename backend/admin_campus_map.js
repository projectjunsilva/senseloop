(() => {
  const viewport = document.querySelector(".campus-map-viewport");
  if (!viewport) return;
  const content = viewport.querySelector(".campus-map-content");
  const controls = viewport.querySelector(".campus-map-controls");
  const zoomIn = controls.querySelector("[data-map-action=in]");
  const zoomOut = controls.querySelector("[data-map-action=out]");
  const reset = controls.querySelector("[data-map-action=reset]");
  const minZoom = 1;
  const maxZoom = 4;
  let zoom = minZoom;
  let x = 0;
  let y = 0;
  let drag;

  function draw() {
    x = Math.max(1 - zoom, Math.min(0, x));
    y = Math.max(1 - zoom, Math.min(0, y));
    content.style.transform = `translate(${x * 100}%, ${y * 100}%) scale(${zoom})`;
    content.style.setProperty("--pin-scale", 1 / zoom);
    viewport.classList.toggle("is-zoomed", zoom > minZoom);
    zoomIn.disabled = zoom === maxZoom;
    zoomOut.disabled = reset.disabled = zoom === minZoom;
  }

  function setZoom(value) {
    const next = Math.max(minZoom, Math.min(maxZoom, value));
    x = 0.5 - (0.5 - x) * next / zoom;
    y = 0.5 - (0.5 - y) * next / zoom;
    zoom = next;
    draw();
  }

  zoomIn.addEventListener("click", () => setZoom(zoom * 1.5));
  zoomOut.addEventListener("click", () => setZoom(zoom / 1.5));
  reset.addEventListener("click", () => setZoom(minZoom));
  viewport.addEventListener("pointerdown", (event) => {
    if (zoom === minZoom || !event.isPrimary || event.button !== 0 || event.target.closest("a, button")) return;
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
    } else return;
    event.preventDefault();
  });
  viewport.addEventListener("focusin", (event) => {
    if (!event.target.matches(".campus-pin") || zoom === minZoom) return;
    const view = viewport.getBoundingClientRect();
    const pin = event.target.getBoundingClientRect();
    if (pin.left < view.left || pin.right > view.right
        || pin.top < view.top || pin.bottom > view.bottom) {
      x += (view.left + view.width / 2 - pin.left - pin.width / 2) / view.width;
      y += (view.top + view.height / 2 - pin.top - pin.height / 2) / view.height;
      draw();
    }
  });

  draw();
  controls.hidden = false;
})();
