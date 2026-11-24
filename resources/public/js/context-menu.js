import {getEntityInfo, spreadsheetCell} from './spreadsheet-dom.js'

// Context menu for spreadsheet cells
const contextMenu = document.getElementById('context-menu')
if (contextMenu) {

    function openContextMenu(x, y, row) {
        const {entityType, entityId} = getEntityInfo(row)

        const deleteButton = contextMenu.querySelector('#context-menu-delete')
        deleteButton.clickHandler = () => {
            htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/delete`, {
                target: row,
                swap: 'delete'
            })
            closeContextMenu()
        }

        contextMenu.style.left = `${x + window.scrollX}px`
        contextMenu.style.top = `${y + window.scrollY}px`
        contextMenu.classList.add('visible')
    }

    function closeContextMenu() {
        contextMenu.classList.remove('visible')
    }

    // Open context menu by right-clicking a table cell
    document.addEventListener('contextmenu', (e) => {
        const cell = e.target.closest(spreadsheetCell)
        if (!cell) {
            return
        }
        const row = cell.closest('tr')
        // Don't show context menu for rows in edit mode
        if (row.classList.contains('editing')) {
            return
        }
        e.preventDefault()
        openContextMenu(e.clientX, e.clientY, row)
    })

    // Close context menu by clicking outside
    document.addEventListener('click', (e) => {
        if (!contextMenu.contains(e.target)) {
            closeContextMenu()
        }
    })

    // Close context menu by pressing Escape
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') {
            closeContextMenu()
        }
    })
}
