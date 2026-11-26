// Some browsers render <select multiple size="1"> as a dropdown, and others as
// a list box which shows only one option at a time. There is no API for asking
// which, so this renders a hidden test element and measures it: the options
// overflow the list box, but they don't overflow the dropdown's button.
export function supportsMultiselectDropdown() {
    const select = document.createElement('select')
    select.multiple = true
    select.size = 1
    select.append(new Option('a'), new Option('b'))
    // It must be in the document to get a layout
    select.style.position = 'absolute'
    select.style.visibility = 'hidden'
    document.body.append(select)
    const dropdown = select.scrollHeight <= select.clientHeight
    select.remove()
    return dropdown
}

// Without the dropdown, the list box is made tall enough to show several options
const maxVisibleOptions = 5
const compactMultiselect = 'select[multiple][size="1"]'

function enlargeMultiselects(root) {
    const selects = Array.from(root.querySelectorAll(compactMultiselect))
    if (root.matches(compactMultiselect)) {
        selects.push(root)
    }
    for (const select of selects) {
        select.size = Math.max(1, Math.min(select.options.length, maxVisibleOptions))
    }
}

if (!supportsMultiselectDropdown()) {
    enlargeMultiselects(document.body)
    // The rows in edit mode are added by htmx
    new MutationObserver((mutations) => {
        for (const mutation of mutations) {
            for (const node of mutation.addedNodes) {
                if (node.nodeType === Node.ELEMENT_NODE) {
                    enlargeMultiselects(node)
                }
            }
        }
    }).observe(document.body, {
        childList: true,
        subtree: true
    })
}
