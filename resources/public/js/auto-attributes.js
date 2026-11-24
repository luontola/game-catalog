// Avoid multiple autofocus attributes in the DOM after htmx swaps.
// Otherwise, the first autofocus in the DOM always grabs the focus.
document.addEventListener('focusin', e => {
    const node = e.target;
    if (node.hasAttribute('autofocus')) {
        if (typeof node.select === 'function') {
            // When autofocus focuses an element with selectable text, the cursor will be
            // in the front of any existing text. We want to select all the text.
            // Then the user can easily replace it or press the right arrow to append text.
            node.select()
        }
        node.removeAttribute('autofocus')
    }
})

// Watch for added elements with auto-scroll-into-view and scroll them into view,
// and for added dialogs with auto-show-modal and open them
const autoAttributeObserver = new MutationObserver((mutations) => {
    for (const mutation of mutations) {
        for (const node of mutation.addedNodes) {
            if (node.nodeType === Node.ELEMENT_NODE) {
                const scrollAttr = 'auto-scroll-into-view';
                if (node.hasAttribute(scrollAttr)) {
                    const prefersReducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
                    node.scrollIntoView({behavior: prefersReducedMotion ? 'instant' : 'smooth', block: 'nearest'})
                    node.removeAttribute(scrollAttr)
                }
                const modalAttr = 'auto-show-modal';
                if (node.hasAttribute(modalAttr) && node.isConnected) {
                    node.removeAttribute(modalAttr)
                    node.showModal()
                }
            }
        }
    }
})
autoAttributeObserver.observe(document.body, {
    childList: true,
    subtree: true
})
