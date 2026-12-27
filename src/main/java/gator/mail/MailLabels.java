package gator.mail;

import java.util.HashMap;
import java.util.Map;
import gator.lib.i18.Messages_es;

/** Spanish labels shared with gator-lib-i18, keyed for the canonical JSON screen. */
final class MailLabels {
    private MailLabels() { }
    static final Map<String, String> TEXT = load();

    private static String message(Messages_es bundle, String key, int index) {
        Object value = bundle.lookup(key);
        return value instanceof String[] plural ? plural[index] : (String) value;
    }

    private static Map<String, String> load() {
        var messages = new Messages_es();
        Map<String, String> labels = new HashMap<>();
        labels.put("PreferencesAndControls", message(messages, "Preferences and controls", 0));
        labels.put("MailboxRulesAndActivity", message(messages, "Mailbox rules and activity", 0));
        labels.put("SignatureAppearanceAndSecurity", message(messages, "Signature, appearance and security", 0));
        labels.put("UserDirectory", message(messages, "User directory", 0));
        labels.put("MailFilters", message(messages, "Mail filters", 0));
        labels.put("Settings", message(messages, "Settings", 0));
        labels.put("Administration", message(messages, "Administration", 0));
        labels.put("Show", message(messages, "Show", 0));
        labels.put("ColumnSelection", message(messages, "Column selection", 0));
        labels.put("Columns", message(messages, "Column", 1));
        labels.put("Filters", message(messages, "Filter", 1));
        labels.put("InboxTotal", message(messages, "Inbox total", 0));
        labels.put("Unread", message(messages, "Unread", 0));
        labels.put("Read", message(messages, "Participio Masculino\004Read", 1));
        labels.put("UpcomingEvents", message(messages, "Upcoming events", 0));
        labels.put("Preview", message(messages, "Preview", 0));
        labels.put("Hidden", message(messages, "Hidden", 0));
        labels.put("Side", message(messages, "Mail · Side", 0));
        labels.put("Bottom", message(messages, "Bottom", 0));
        labels.put("BackToMail", message(messages, "Back to mail", 0));
        labels.put("Compose", message(messages, "Compose", 0));
        labels.put("ShowFolders", message(messages, "Show folders", 0));
        labels.put("NewFolder", message(messages, "New folder", 0));
        labels.put("Starred", message(messages, "Starred", 0));
        labels.put("Archived", message(messages, "Mail · Archived", 0));
        labels.put("JunkMail", message(messages, "Junk mail", 0));
        labels.put("Attachments", message(messages, "Attachment", 1));
        labels.put("Subject", message(messages, "Subject", 0));
        labels.put("AttachmentSize", message(messages, "Attachment size", 0));
        labels.put("Date", message(messages, "Date", 0));
        labels.put("From", message(messages, "Mail · From", 0));
        labels.put("To", message(messages, "To", 0));
        labels.put("ChooseAnImage", message(messages, "Choose an image", 0));
        labels.put("Appearance", message(messages, "Appearance", 0));
        labels.put("UserSignature", message(messages, "User signature", 0));
        labels.put("Security", message(messages, "Security", 0));
        labels.put("CreateFilter", message(messages, "Create filter", 0));
        labels.put("AddUser", message(messages, "Add user", 0));
        labels.put("Reading", message(messages, "Reading", 0));
        labels.put("UnreadOnly", message(messages, "Unread only", 0));
        labels.put("ReadOnlyMessages", message(messages, "Read only messages", 0));
        labels.put("WithAttachments", message(messages, "With attachments", 0));
        labels.put("MessageExcerpt", message(messages, "Message excerpt", 0));
        labels.put("Move", message(messages, "Move", 0));
        labels.put("MarkAsUnread", message(messages, "Mark as unread", 0));
        labels.put("ExpandReader", message(messages, "Expand reader", 0));
        labels.put("ChangeListSize", message(messages, "Change list size", 0));
        labels.put("InboxFilters", message(messages, "Inbox filters", 0));
        labels.put("Reply", message(messages, "Reply", 0));
        labels.put("Forward", message(messages, "Forward", 0));
        labels.put("Archive", message(messages, "Archive", 0));
        labels.put("SearchDirectory", message(messages, "Search directory", 0));
        labels.put("SearchMyFilters", message(messages, "Search my filters", 0));
        labels.put("SearchGlobalSpam", message(messages, "Search global spam", 0));
        labels.put("Active", message(messages, "Active", 0));
        labels.put("Paused", message(messages, "Mail · Paused", 0));
        labels.put("HasAccess", message(messages, "Has access", 0));
        labels.put("NoAccess", message(messages, "No access", 0));
        labels.put("DeleteRule", message(messages, "Delete rule", 0));
        labels.put("Edit", message(messages, "Edit", 0));
        labels.put("Cancel", message(messages, "Cancel", 0));
        labels.put("CancelSelection", message(messages, "Cancel selection", 0));
        labels.put("FilterServiceActivity", message(messages, "Filter service activity", 0));
        labels.put("ViewHeaders", message(messages, "View headers", 0));
        labels.put("SelectAMessageToReadItHere", message(messages, "Select a message to read it here.", 0));
        labels.put("TheSenderAndSubjectAreAlwaysVisible", message(messages, "The sender and subject are always visible", 0));
        labels.put("TheOperationCouldNotBeCompleted", message(messages, "The operation could not be completed.", 0));
        labels.put("NoMatches", message(messages, "No matches", 0));
        labels.put("SelectAll", message(messages, "Select all", 0));
        labels.put("MoreActions", message(messages, "Additional actions", 0));
        labels.put("DragToResize", message(messages, "Drag to resize", 0));
        labels.put("Mail", message(messages, "Mail", 0));
        labels.put("Contacts", message(messages, "Contact", 1));
        labels.put("Calendar", message(messages, "Calendar", 0));
        labels.put("SignOut", message(messages, "Sign out", 0));
        labels.put("PersonalFolders", message(messages, "Personal folders", 0));
        labels.put("PreviewPosition", message(messages, "Preview position", 0));
        labels.put("MailboxIndicators", message(messages, "Mailbox indicators", 0));
        labels.put("MarkAsRead", message(messages, "Mark as read", 0));
        labels.put("Sender", message(messages, "From", 0));
        labels.put("Body", message(messages, "Content", 0));
        labels.put("Cc", message(messages, "CC", 0));
        labels.put("Bcc", message(messages, "BCC", 0));
        labels.put("NameOrEmail", message(messages, "Name or email", 0));
        labels.put("SubjectKeywords", message(messages, "Subject keywords", 0));
        labels.put("MessageText", message(messages, "Message text", 0));
        labels.put("EveryField", message(messages, "The message must match all the fields you fill in.", 0));
        labels.put("PoolName", message(messages, "Name", 0));
        labels.put("PoolActions", message(messages, "Action", 1));
        labels.put("PoolGroups", message(messages, "Group", 1));
        labels.put("PoolStatus", message(messages, "Status", 0));
        labels.put("PoolValue", message(messages, "Value", 0));
        labels.put("PoolType", message(messages, "Type", 0));
        labels.put("PoolDelete", message(messages, "Delete", 0));
        labels.put("SearchContacts", message(messages, "Search contacts", 0));
        labels.put("ContactOwner", message(messages, "Contact owner", 0));
        labels.put("MailboxContacts", message(messages, "Mailbox contacts", 0));
        labels.put("WriteContact", message(messages, "Write to contact", 0));
        labels.put("NewContact", message(messages, "New contact", 0));
        labels.put("Messages", message(messages, "Messages", 0));
        labels.put("AddedBy", message(messages, "Added by", 0));
        labels.put("SearchFolders", message(messages, "Search folders", 0));
        labels.put("SearchActivity", message(messages, "Search activity", 0));
        labels.put("DeleteContact", message(messages, "Delete contact", 0));
        labels.put("DeleteFolder", message(messages, "Delete folder", 0));
        return Map.copyOf(labels);
    }
}
