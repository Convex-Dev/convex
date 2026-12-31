package convex.gui.social;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.gui.identity.Identity;
import convex.gui.identity.IdentityChip;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;

/** Shared pieces of the social views. */
final class SocialWidgets {
	private static final DateTimeFormatter TIME=DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);

	private SocialWidgets() {}

	/** A chip showing a person with the names a row holds for them, and what the user can do as them on the session's node. */
	static IdentityChip chip(Form form,SocialSession session,AString did,AHashMap<Keyword,ACell> row) {
		var chip=new IdentityChip(KeyRing.get(),form);
		chip.setIdentity(Identity.of(did),Names.of(row.get(SocialSession.LOCAL_NAME),row.get(SocialSession.NAME)),
			session.node().getDIDAuthorizer());
		return chip;
	}

	static String time(long timestamp) {
		return TIME.format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()));
	}
}
