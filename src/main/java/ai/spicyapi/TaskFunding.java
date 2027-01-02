package ai.spicyapi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

/**
 * Which funds paid a settled task's final charge. The parts always add up to
 * {@link TaskRecord#cost()}; a later manual refund does not change them.
 *
 * @param prepaid paid from the prepaid balance
 * @param bonus   paid from promotional or bonus grants
 * @param credit  drawn against an approved credit facility, or {@code null} when none was
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskFunding(BigDecimal prepaid, BigDecimal bonus, BigDecimal credit) {
}
