package convex.db.psql.msg;

import convex.db.psql.PgMessage;
import io.netty.buffer.ByteBuf;

/**
 * PortalSuspended message - ends an Execute that reached its row limit, in place of
 * CommandComplete. Another Execute of the portal continues from the next row.
 */
public class PortalSuspended extends PgMessage {

	public static final PortalSuspended INSTANCE = new PortalSuspended();

	private PortalSuspended() {}

	@Override
	public byte getType() {
		return PORTAL_SUSPENDED;
	}

	@Override
	public void write(ByteBuf buf) {
		buf.writeByte(PORTAL_SUSPENDED);
		buf.writeInt(4); // length (just the length field itself)
	}
}
