/*
 * (c) Kitodo. Key to digital objects e. V. <contact@kitodo.org>
 *
 * This file is part of the Kitodo project.
 *
 * It is licensed under GNU General Public License version 3 or later.
 *
 * For the full copyright and license information, please read the
 * GPL3-License.txt file that was distributed with this source code.
 */

package org.kitodo.exceptions;

import java.io.IOException;

/**
 * Exception thrown if the structuring proposal is invalid.
 */
public class StructuringImportException extends IOException {

    /**
     * Creates a new exception.
     *
     * @param message
     *            description of the error
     */
    public StructuringImportException(String message) {
        super(message);
    }
}
